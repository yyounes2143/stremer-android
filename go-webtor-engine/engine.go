package webtorengine

import (
	"bytes"
	"context"
	"encoding/base32"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/anacrolix/dht/v2"
	"github.com/anacrolix/dht/v2/krpc"
	"github.com/anacrolix/log"
	"github.com/anacrolix/torrent"
	"github.com/anacrolix/torrent/metainfo"
	"golang.org/x/time/rate"
)

const (
	engineVersionStr  = "WebtorCore-anacrolix/3.0"
	dhtNodesFileName  = "webtor_dht_nodes.json"
	maxSavedDHTNodes  = 128
	dhtSaveMinBackoff = 30 * time.Second
)

var (
	hexHashRegex    = regexp.MustCompile(`(?i)(?:btih:|^)([0-9a-f]{40})(?:[^0-9a-f]|$)`)
	anyHexHashRegex = regexp.MustCompile(`(?i)([0-9a-f]{40})`)
	base32HashRegex = regexp.MustCompile(`(?i)(?:btih:|^)([a-z2-7]{32})(?:[^a-z2-7]|$)`)
	rawTrParamRegex = regexp.MustCompile(`(?i)(?:^|[?&])tr=([^&\s]+)`)

	// Deduplicated tracker tiers: tier 0 = fast UDP trackers, tier 1 = HTTP/HTTPS fallbacks.
	verifiedTrackers = deduplicateTrackerTiers([][]string{
		{
			"udp://tracker.opentrackr.org:1337/announce",
			"udp://open.stealth.si:80/announce",
			"udp://tracker.torrent.eu.org:451/announce",
			"udp://exodus.desync.com:6969/announce",
			"udp://open.demonii.com:1337/announce",
			"udp://tracker.dler.org:6969/announce",
			"udp://explodie.org:6969/announce",
			"udp://tracker.filemail.com:6969/announce",
			"udp://tracker.nyaa.vc:6969/announce",
			"udp://tracker.bittor.pw:1337/announce",
			"udp://p4p.arenabg.com:1337/announce",
		},
		{
			"http://tracker.opentrackr.org:1337/announce",
			"https://tracker.opentrackr.org:443/announce",
			"http://tracker.dler.org:6969/announce",
			"http://open.acgnxtracker.com:80/announce",
			"https://tracker.bt4g.com:443/announce",
		},
	})

	verifiedTrackerSet = buildTrackerSet(verifiedTrackers)

	videoExtensions = map[string]bool{
		".mkv": true, ".mp4": true, ".avi": true, ".webm": true,
		".mov": true, ".m4v": true, ".ts": true, ".wmv": true,
	}
)

func deduplicateTrackerTiers(tiers [][]string) [][]string {
	seen := make(map[string]bool)
	out := make([][]string, 0, len(tiers))
	for _, tier := range tiers {
		clean := make([]string, 0, len(tier))
		for _, raw := range tier {
			tr := strings.TrimSpace(raw)
			if tr == "" || seen[tr] {
				continue
			}
			seen[tr] = true
			clean = append(clean, tr)
		}
		if len(clean) > 0 {
			out = append(out, clean)
		}
	}
	return out
}

func buildTrackerSet(tiers [][]string) map[string]bool {
	set := make(map[string]bool)
	for _, tier := range tiers {
		for _, tr := range tier {
			set[tr] = true
		}
	}
	return set
}

type engineSettings struct {
	CacheSize                int64 `json:"CacheSize"`
	ReaderReadAHead          int   `json:"ReaderReadAHead"`
	PreloadCache             int   `json:"PreloadCache"`
	PreloadBuffer            bool  `json:"PreloadBuffer"`
	ResponsiveMode           bool  `json:"ResponsiveMode"`
	UseDisk                  bool  `json:"UseDisk"`
	ConnectionsLimit         int   `json:"ConnectionsLimit"`
	RetrackersMode           int   `json:"RetrackersMode"`
	DownloadRateLimit        int   `json:"DownloadRateLimit"`
	UploadRateLimit          int   `json:"UploadRateLimit"`
	DisableTCP               bool  `json:"DisableTCP"`
	DisableUTP               bool  `json:"DisableUTP"`
	DisableDHT               bool  `json:"DisableDHT"`
	DisablePEX               bool  `json:"DisablePEX"`
	DisableUPNP              bool  `json:"DisableUPNP"`
	ForceEncrypt             bool  `json:"ForceEncrypt"`
	EnableIPv6               bool  `json:"EnableIPv6"`
	TorrentDisconnectTimeout int   `json:"TorrentDisconnectTimeout"`
}

func defaultEngineSettings() engineSettings {
	return engineSettings{
		CacheSize:                160 * 1024 * 1024,
		ReaderReadAHead:          95,
		PreloadCache:             2,
		PreloadBuffer:            false,
		ResponsiveMode:           true,
		UseDisk:                  false,
		ConnectionsLimit:         200,
		RetrackersMode:           1,
		DownloadRateLimit:        0,
		UploadRateLimit:          512,
		DisableTCP:               false,
		DisableUTP:               false,
		DisableDHT:               false,
		DisablePEX:               false,
		DisableUPNP:              true,
		ForceEncrypt:             false,
		EnableIPv6:               false,
		TorrentDisconnectTimeout: 45,
	}
}

type speedSample struct {
	bytes int64
	at    time.Time
	bps   int64
}

type torrentEntry struct {
	t            *torrent.Torrent
	title        string
	lastSpeed    speedSample
	pinnedPieces []int
	preloadSize  int64
	cancelMeta   context.CancelFunc
	dropped      bool
	metaSaved    atomic.Bool
	mu           sync.Mutex
}

func (e *torrentEntry) cancelFastMeta() {
	e.mu.Lock()
	cancel := e.cancelMeta
	e.cancelMeta = nil
	e.mu.Unlock()
	if cancel != nil {
		cancel()
	}
}

type coreServer struct {
	mu            sync.Mutex
	port          int
	cacheDir      string
	running       bool
	settings      engineSettings
	storage       *ramStorage
	linger        *lingerManager
	client        *torrent.Client
	uploadLimiter *rate.Limiter
	httpSrv       *http.Server
	listener      net.Listener
	entries       map[metainfo.Hash]*torrentEntry
	entriesMu     sync.RWMutex
	dhtSaveMu     sync.Mutex
	lastDHTSave   time.Time
}

var (
	globalMu     sync.Mutex
	globalServer *coreServer
)

// EngineVersion returns the version string served on /echo.
func EngineVersion() string {
	return engineVersionStr
}

// IsRunning returns true if the embedded Webtor-Core loopback server is active.
func IsRunning() bool {
	globalMu.Lock()
	defer globalMu.Unlock()
	return globalServer != nil && globalServer.running
}

// StartServer starts the embedded Webtor-Core (anacrolix/torrent + SetResponsive + Linger + Warmup + RAM LRU)
// HTTP server on 127.0.0.1:<port>. Safe to call multiple times (idempotent if already running).
func StartServer(port int, cacheDir string) error {
	globalMu.Lock()
	defer globalMu.Unlock()

	if globalServer != nil && globalServer.running && globalServer.port == port {
		return nil
	}
	if globalServer != nil {
		globalServer.shutdown()
		globalServer = nil
	}

	if port <= 0 {
		port = 8095
	}

	sets := defaultEngineSettings()
	ramStore := newRAMStorage(sets.CacheSize)
	linger := newLingerManager(20 * time.Second)
	linger.SetCanClear(func(ih metainfo.Hash, pieceIdx int) bool {
		return !ramStore.IsPinnedOrActive(ih, pieceIdx)
	})

	cfg := torrent.NewDefaultClientConfig()
	cfg.DefaultStorage = ramStore
	cfg.DataDir = cacheDir
	cfg.ListenPort = 0 // random ephemeral port avoids conflicts on Android
	cfg.NoUpload = false
	cfg.Seed = false
	cfg.DisableIPv6 = !sets.EnableIPv6
	cfg.NoDefaultPortForwarding = sets.DisableUPNP
	cfg.DisableWebtorrent = true
	cfg.DisableWebseeds = false
	cfg.DisableTCP = sets.DisableTCP
	cfg.DisableUTP = sets.DisableUTP
	cfg.NoDHT = sets.DisableDHT
	cfg.DisablePEX = sets.DisablePEX
	cfg.EstablishedConnsPerTorrent = sets.ConnectionsLimit
	cfg.HalfOpenConnsPerTorrent = 80
	cfg.NominalDialTimeout = 4 * time.Second
	cfg.DropMutuallyCompletePeers = true
	cfg.AcceptPeerConnections = true
	cfg.HTTPDialContext = androidDialContext
	if sets.ForceEncrypt {
		cfg.HeaderObfuscationPolicy = torrent.HeaderObfuscationPolicy{
			Preferred:        true,
			RequirePreferred: true,
		}
	}
	var uploadLimiter *rate.Limiter
	if sets.UploadRateLimit > 0 {
		bps := sets.UploadRateLimit * 1024
		burst := bps
		if burst < 64*1024 {
			burst = 64 * 1024
		}
		uploadLimiter = rate.NewLimiter(rate.Limit(bps), burst)
		cfg.UploadRateLimiter = uploadLimiter
	}
	if cacheDir != "" {
		savedNodes := loadSavedDHTNodes(filepath.Join(cacheDir, dhtNodesFileName))
		cfg.DhtStartingNodes = func(network string) dht.StartingNodesGetter {
			return func() ([]dht.Addr, error) {
				var out []dht.Addr
				seen := make(map[string]bool)
				if len(savedNodes) > 0 {
					if resolved, err := dht.ResolveHostPorts(savedNodes); err == nil {
						for _, addr := range resolved {
							key := addr.String()
							if !seen[key] {
								seen[key] = true
								out = append(out, addr)
							}
						}
					}
				}
				if defaults, err := dht.GlobalBootstrapAddrs(network); err == nil {
					for _, addr := range defaults {
						key := addr.String()
						if !seen[key] {
							seen[key] = true
							out = append(out, addr)
						}
					}
				} else if len(out) == 0 {
					return nil, err
				}
				return out, nil
			}
		}
	}
	cfg.Logger = log.Default.FilterLevel(log.Critical)

	btClient, err := torrent.NewClient(cfg)
	if err != nil {
		_ = ramStore.Close()
		return fmt.Errorf("failed to create anacrolix torrent client: %w", err)
	}

	addr := fmt.Sprintf("127.0.0.1:%d", port)
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		btClient.Close()
		_ = ramStore.Close()
		return fmt.Errorf("failed to bind loopback %s: %w", addr, err)
	}

	srv := &coreServer{
		port:          port,
		cacheDir:      cacheDir,
		running:       true,
		settings:      sets,
		storage:       ramStore,
		linger:        linger,
		client:        btClient,
		uploadLimiter: uploadLimiter,
		listener:      ln,
		entries:       make(map[metainfo.Hash]*torrentEntry),
	}

	// Notify anacrolix/torrent whenever a piece is evicted from the RAM ring cache
	// so rewind/seek re-downloads cleanly instead of hitting io.EOF.
	ramStore.SetOnEvict(func(ih metainfo.Hash, pieceIdx int) {
		srv.entriesMu.RLock()
		entry := srv.entries[ih]
		srv.entriesMu.RUnlock()
		if entry != nil && entry.t != nil && entry.t.Info() != nil && pieceIdx >= 0 && pieceIdx < entry.t.NumPieces() {
			entry.t.Piece(pieceIdx).UpdateCompletion()
		}
	})

	mux := http.NewServeMux()
	mux.HandleFunc("/echo", srv.handleEcho)
	mux.HandleFunc("/settings", srv.handleSettings)
	mux.HandleFunc("/torrents", srv.handleTorrents)
	mux.HandleFunc("/torrent/upload", srv.handleTorrentUpload)
	mux.HandleFunc("/stream/", srv.handleStream)
	mux.HandleFunc("/stream", srv.handleStream)

	srv.httpSrv = &http.Server{
		Handler:           mux,
		ReadHeaderTimeout: 10 * time.Second,
	}

	go func() {
		_ = srv.httpSrv.Serve(ln)
	}()

	globalServer = srv
	return nil
}

// StopServer cleanly shuts down the loopback server, torrent client, and frees all RAM cache.
func StopServer() {
	globalMu.Lock()
	defer globalMu.Unlock()
	if globalServer != nil {
		globalServer.shutdown()
		globalServer = nil
	}
}

func (s *coreServer) shutdown() {
	s.mu.Lock()
	if !s.running {
		s.mu.Unlock()
		return
	}
	s.running = false
	s.mu.Unlock()

	// Persist learned DHT nodes before tearing down the client.
	s.maybeSaveDHTNodes(true)

	s.entriesMu.RLock()
	for _, entry := range s.entries {
		entry.cancelFastMeta()
	}
	s.entriesMu.RUnlock()

	if s.linger != nil {
		s.linger.CancelAll()
	}
	if s.httpSrv != nil {
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		_ = s.httpSrv.Shutdown(ctx)
		cancel()
	}
	if s.listener != nil {
		_ = s.listener.Close()
	}
	if s.client != nil {
		s.client.Close()
	}
	if s.storage != nil {
		_ = s.storage.Close()
	}
	s.entriesMu.Lock()
	s.entries = make(map[metainfo.Hash]*torrentEntry)
	s.entriesMu.Unlock()
}

func (s *coreServer) currentConnectionsLimit() int {
	s.mu.Lock()
	limit := s.settings.ConnectionsLimit
	s.mu.Unlock()
	return limit
}

func (s *coreServer) handleEcho(w http.ResponseWriter, _ *http.Request) {
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write([]byte(engineVersionStr))
}

func (s *coreServer) handleSettings(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	var req struct {
		Action string          `json:"action"`
		Sets   json.RawMessage `json:"sets"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 256*1024)).Decode(&req); err != nil {
		http.Error(w, `{"error":"invalid json"}`, http.StatusBadRequest)
		return
	}

	switch strings.ToLower(req.Action) {
	case "get":
		s.mu.Lock()
		cur := s.settings
		s.mu.Unlock()
		_ = json.NewEncoder(w).Encode(cur)
	case "set":
		s.mu.Lock()
		updated := s.settings
		if len(req.Sets) > 0 {
			_ = json.Unmarshal(req.Sets, &updated)
		}
		if updated.CacheSize < 32*1024*1024 {
			updated.CacheSize = 64 * 1024 * 1024
		}
		if updated.CacheSize > 256*1024*1024 {
			updated.CacheSize = 256 * 1024 * 1024
		}
		if updated.ConnectionsLimit < 40 {
			updated.ConnectionsLimit = 100
		}
		if updated.ConnectionsLimit > 300 {
			updated.ConnectionsLimit = 300
		}
		s.settings = updated
		limiter := s.uploadLimiter
		store := s.storage
		s.mu.Unlock()

		// Apply dynamic settings outside s.mu to avoid stalling control endpoints during eviction.
		if store != nil {
			store.SetCapacity(updated.CacheSize)
		}
		if limiter != nil {
			if updated.UploadRateLimit <= 0 {
				limiter.SetLimit(rate.Inf)
			} else {
				bps := updated.UploadRateLimit * 1024
				burst := bps
				if burst < 64*1024 {
					burst = 64 * 1024
				}
				limiter.SetLimit(rate.Limit(bps))
				limiter.SetBurst(burst)
			}
		}
		s.entriesMu.RLock()
		snapshot := make([]*torrentEntry, 0, len(s.entries))
		for _, entry := range s.entries {
			snapshot = append(snapshot, entry)
		}
		s.entriesMu.RUnlock()
		for _, entry := range snapshot {
			if entry != nil && entry.t != nil {
				entry.t.SetMaxEstablishedConns(updated.ConnectionsLimit)
			}
		}

		_, _ = w.Write([]byte(`{"ok":true}`))
	default:
		http.Error(w, `{"error":"unsupported action"}`, http.StatusBadRequest)
	}
}

func (s *coreServer) handleTorrents(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	var req struct {
		Action string `json:"action"`
		Link   string `json:"link"`
		Hash   string `json:"hash"`
		Title  string `json:"title"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 512*1024)).Decode(&req); err != nil {
		http.Error(w, `{"error":"invalid json"}`, http.StatusBadRequest)
		return
	}

	switch strings.ToLower(req.Action) {
	case "add":
		entry, err := s.addOrGetTorrent(r.Context(), req.Link, req.Title)
		if err != nil {
			http.Error(w, fmt.Sprintf(`{"error":%q}`, err.Error()), http.StatusBadRequest)
			return
		}
		_ = json.NewEncoder(w).Encode(s.buildTorrentJSON(entry))

	case "get":
		ih, ok := parseInfoHash(req.Hash)
		if !ok {
			http.Error(w, `{"error":"invalid hash"}`, http.StatusBadRequest)
			return
		}
		s.entriesMu.RLock()
		entry := s.entries[ih]
		s.entriesMu.RUnlock()
		if entry == nil {
			http.Error(w, `{"error":"not found"}`, http.StatusNotFound)
			return
		}
		_ = json.NewEncoder(w).Encode(s.buildTorrentJSON(entry))

	case "drop":
		ih, ok := parseInfoHash(req.Hash)
		if ok {
			s.dropTorrent(ih)
		}
		_, _ = w.Write([]byte(`{"ok":true}`))

	default:
		http.Error(w, `{"error":"unsupported action"}`, http.StatusBadRequest)
	}
}

func (s *coreServer) handleTorrentUpload(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	if r.Method != http.MethodPost {
		http.Error(w, `{"error":"method not allowed"}`, http.StatusMethodNotAllowed)
		return
	}

	var rawBytes []byte
	var title string
	ct := strings.ToLower(r.Header.Get("Content-Type"))
	if strings.Contains(ct, "multipart/form-data") {
		if err := r.ParseMultipartForm(maxTorrentMetaBytes); err != nil {
			http.Error(w, `{"error":"invalid multipart form"}`, http.StatusBadRequest)
			return
		}
		title = strings.TrimSpace(r.FormValue("title"))
		f, _, err := r.FormFile("file")
		if err != nil {
			http.Error(w, `{"error":"missing file field"}`, http.StatusBadRequest)
			return
		}
		defer f.Close()
		rawBytes, err = io.ReadAll(io.LimitReader(f, maxTorrentMetaBytes))
		if err != nil || len(rawBytes) < 32 {
			http.Error(w, `{"error":"invalid torrent payload"}`, http.StatusBadRequest)
			return
		}
	} else {
		var err error
		rawBytes, err = io.ReadAll(io.LimitReader(r.Body, maxTorrentMetaBytes))
		if err != nil || len(rawBytes) < 32 {
			http.Error(w, `{"error":"invalid torrent payload"}`, http.StatusBadRequest)
			return
		}
	}

	trimmed := bytes.TrimSpace(rawBytes)
	mi, err := metainfo.Load(bytes.NewReader(trimmed))
	if err != nil || mi == nil {
		http.Error(w, `{"error":"failed to decode torrent"}`, http.StatusBadRequest)
		return
	}

	entry, err := s.addOrGetMetainfo(mi, title)
	if err != nil {
		http.Error(w, fmt.Sprintf(`{"error":%q}`, err.Error()), http.StatusBadRequest)
		return
	}
	if entry.metaSaved.CompareAndSwap(false, true) {
		hexLower := strings.ToLower(mi.HashInfoBytes().HexString())
		rawCopy := make([]byte, len(trimmed))
		copy(rawCopy, trimmed)
		go s.saveDiskCachedMetainfo(hexLower, rawCopy)
	}
	_ = json.NewEncoder(w).Encode(s.buildTorrentJSON(entry))
}

func (s *coreServer) addOrGetMetainfo(mi *metainfo.MetaInfo, title string) (*torrentEntry, error) {
	ih := mi.HashInfoBytes()
	s.entriesMu.RLock()
	if existing := s.entries[ih]; existing != nil {
		s.entriesMu.RUnlock()
		return existing, nil
	}
	s.entriesMu.RUnlock()

	t, err := s.client.AddTorrent(mi)
	if err != nil {
		return nil, err
	}
	t.SetMaxEstablishedConns(s.currentConnectionsLimit())
	t.AddTrackers(verifiedTrackers)

	initStats := t.Stats()
	entry := &torrentEntry{
		t:     t,
		title: strings.TrimSpace(title),
		lastSpeed: speedSample{
			bytes: (&initStats.BytesReadUsefulData).Int64(),
			at:    time.Now(),
		},
	}

	s.entriesMu.Lock()
	if prev, exists := s.entries[ih]; exists {
		s.entriesMu.Unlock()
		return prev, nil
	}
	s.entries[ih] = entry
	s.entriesMu.Unlock()
	return entry, nil
}

func (s *coreServer) tryLoadDiskCachedMetainfo(ih metainfo.Hash) *metainfo.MetaInfo {
	if s.cacheDir == "" {
		return nil
	}
	hexLower := strings.ToLower(ih.HexString())
	candidates := []string{
		filepath.Join(filepath.Dir(s.cacheDir), "torrent_files_v1", hexLower+".torrent"),
		filepath.Join(s.cacheDir, hexLower+".torrent"),
	}
	for _, p := range candidates {
		raw, err := os.ReadFile(p)
		if err != nil || len(raw) < 32 {
			continue
		}
		mi, err := metainfo.Load(bytes.NewReader(bytes.TrimSpace(raw)))
		if err == nil && mi != nil && mi.HashInfoBytes() == ih {
			return mi
		}
	}
	return nil
}

// applyFetchedMetainfo adds fetched metadata ONLY if entry has not been dropped or replaced,
// preventing dropped magnets from resurrecting as untracked zombie torrents.
func (s *coreServer) applyFetchedMetainfo(entry *torrentEntry, ih metainfo.Hash, metaCtx context.Context, fetched *fetchedMetainfo) bool {
	if entry == nil || fetched == nil || fetched.mi == nil || metaCtx.Err() != nil {
		return false
	}
	s.entriesMu.RLock()
	current := s.entries[ih]
	s.entriesMu.RUnlock()
	if current != entry {
		return false
	}

	entry.mu.Lock()
	defer entry.mu.Unlock()
	if entry.dropped || metaCtx.Err() != nil {
		return false
	}
	if entry.t != nil && entry.t.Info() == nil {
		_, _ = s.client.AddTorrent(fetched.mi)
		return true
	}
	return false
}

func (s *coreServer) addOrGetTorrent(_ context.Context, rawLink string, title string) (*torrentEntry, error) {
	link := strings.TrimSpace(rawLink)
	if link == "" {
		return nil, errors.New("empty torrent link")
	}

	ih, hasHash := parseInfoHash(link)
	if hasHash {
		s.entriesMu.RLock()
		if existing := s.entries[ih]; existing != nil {
			s.entriesMu.RUnlock()
			return existing, nil
		}
		s.entriesMu.RUnlock()

		// Tier-0 0ms disk cache hit from shared Kotlin TorrentFileCacheStore
		if cachedMi := s.tryLoadDiskCachedMetainfo(ih); cachedMi != nil {
			entry, err := s.addOrGetMetainfo(cachedMi, title)
			if err == nil {
				entry.metaSaved.Store(true)
				if extraTrackers := filterNewTrackers(extractMagnetTrackers(link)); len(extraTrackers) > 0 {
					entry.t.AddTrackers([][]string{extraTrackers})
				}
				return entry, nil
			}
		}
	}

	// Zero-delay instant magnet registration: NEVER block waiting on public HTTPS .torrent mirrors
	// before connecting to trackers & DHT! Add the magnet immediately AND race HTTPS mirrors in parallel.
	magnetURI := link
	if !strings.HasPrefix(strings.ToLower(magnetURI), "magnet:") {
		if !hasHash {
			return nil, errors.New("invalid magnet or infohash")
		}
		magnetURI = "magnet:?xt=urn:btih:" + ih.HexString()
	}
	t, err := s.client.AddMagnet(magnetURI)
	if err != nil && hasHash {
		cleanMagnet := "magnet:?xt=urn:btih:" + strings.ToLower(ih.HexString())
		t, err = s.client.AddMagnet(cleanMagnet)
	}
	if err != nil {
		return nil, err
	}

	t.SetMaxEstablishedConns(s.currentConnectionsLimit())
	t.AddTrackers(verifiedTrackers)
	if extraTrackers := filterNewTrackers(extractMagnetTrackers(link)); len(extraTrackers) > 0 {
		t.AddTrackers([][]string{extraTrackers})
	}

	resolvedHash := t.InfoHash()
	initStats := t.Stats()
	entry := &torrentEntry{
		t:     t,
		title: strings.TrimSpace(title),
		lastSpeed: speedSample{
			bytes: (&initStats.BytesReadUsefulData).Int64(),
			at:    time.Now(),
		},
	}

	needMetaRace := hasHash && t.Info() == nil
	var metaCtx context.Context
	var cancelMeta context.CancelFunc
	if needMetaRace {
		metaCtx, cancelMeta = context.WithCancel(context.Background())
		entry.cancelMeta = cancelMeta
	}

	s.entriesMu.Lock()
	if prev, exists := s.entries[resolvedHash]; exists {
		s.entriesMu.Unlock()
		if cancelMeta != nil {
			cancelMeta()
		}
		return prev, nil
	}
	s.entries[resolvedHash] = entry
	s.entriesMu.Unlock()

	// Parallel HTTPS `.torrent` fast-cache race + peer ut_metadata write-back into shared disk cache
	if needMetaRace {
		hashHex := strings.ToLower(resolvedHash.HexString())
		go func(e *torrentEntry, hash metainfo.Hash, hexStr string, ctx context.Context) {
			raceCtx, cancel := context.WithTimeout(ctx, 3200*time.Millisecond)
			defer cancel()
			if fetched := fetchFastMetainfo(raceCtx, hexStr); fetched != nil {
				s.applyFetchedMetainfo(e, hash, ctx, fetched)
				if e.metaSaved.CompareAndSwap(false, true) {
					s.saveDiskCachedMetainfo(hexStr, fetched.raw)
				}
			}
		}(entry, resolvedHash, hashHex, metaCtx)

		go func(e *torrentEntry, target *torrent.Torrent, hexStr string) {
			timer := time.NewTimer(90 * time.Second)
			defer timer.Stop()
			select {
			case <-target.GotInfo():
				e.cancelFastMeta()
				if e.metaSaved.CompareAndSwap(false, true) {
					mi := target.Metainfo()
					var buf bytes.Buffer
					if err := mi.Write(&buf); err == nil && buf.Len() >= 32 {
						s.saveDiskCachedMetainfo(hexStr, buf.Bytes())
					}
				}
				s.maybeSaveDHTNodes(false)
			case <-target.Closed():
				e.cancelFastMeta()
			case <-timer.C:
				e.cancelFastMeta()
			}
		}(entry, t, hashHex)
	}

	return entry, nil
}

func (s *coreServer) dropTorrent(ih metainfo.Hash) {
	s.linger.Cancel(ih)
	s.entriesMu.Lock()
	entry := s.entries[ih]
	delete(s.entries, ih)
	s.entriesMu.Unlock()

	if entry == nil {
		return
	}
	entry.mu.Lock()
	entry.dropped = true
	cancel := entry.cancelMeta
	entry.cancelMeta = nil
	t := entry.t
	entry.mu.Unlock()

	if cancel != nil {
		cancel()
	}
	if t != nil {
		t.Drop()
	}
}

type fileStatJSON struct {
	ID     int    `json:"id"`
	Path   string `json:"path"`
	Length int64  `json:"length"`
}

type torrentInfoJSON struct {
	Hash             string         `json:"hash"`
	Title            string         `json:"title"`
	Stat             int            `json:"stat"`
	StatString       string         `json:"stat_string"`
	DownloadSpeed    int64          `json:"download_speed"`
	ActivePeers      int            `json:"active_peers"`
	TotalPeers       int            `json:"total_peers"`
	ConnectedSeeders int            `json:"connected_seeders"`
	TorrentSize      int64          `json:"torrent_size"`
	PreloadedBytes   int64          `json:"preloaded_bytes"`
	PreloadSize      int64          `json:"preload_size"`
	FileStats        []fileStatJSON `json:"file_stats"`
}

func (s *coreServer) buildTorrentJSON(entry *torrentEntry) torrentInfoJSON {
	t := entry.t
	ih := t.InfoHash()
	stats := t.Stats()
	now := time.Now()
	curBytes := (&stats.BytesReadUsefulData).Int64()

	entry.mu.Lock()
	dt := now.Sub(entry.lastSpeed.at).Seconds()
	if dt >= 0.45 {
		delta := curBytes - entry.lastSpeed.bytes
		if delta < 0 {
			delta = 0
		}
		entry.lastSpeed.bps = int64(float64(delta) / dt)
		entry.lastSpeed.bytes = curBytes
		entry.lastSpeed.at = now
	}
	speedBps := entry.lastSpeed.bps
	preloadSize := entry.preloadSize
	var pinnedCopy []int
	if len(entry.pinnedPieces) > 0 {
		pinnedCopy = make([]int, len(entry.pinnedPieces))
		copy(pinnedCopy, entry.pinnedPieces)
	}
	title := entry.title
	entry.mu.Unlock()

	var preloaded int64
	if len(pinnedCopy) > 0 && s.storage != nil {
		preloaded = s.storage.BytesStored(ih, pinnedCopy)
		if preloadSize > 0 && preloaded > preloadSize {
			preloaded = preloadSize
		}
	}

	var filesJSON []fileStatJSON
	var totalSize int64
	statCode := 2
	statStr := "Torrent getting info"

	if t.Info() != nil {
		statCode = 3
		statStr = "Torrent working"
		totalSize = t.Length()
		if title == "" {
			title = t.Name()
		}
		files := t.Files()
		filesJSON = make([]fileStatJSON, 0, len(files))
		for idx, f := range files {
			filesJSON = append(filesJSON, fileStatJSON{
				ID:     idx + 1, // 1-based TorrServer convention
				Path:   f.DisplayPath(),
				Length: f.Length(),
			})
		}
	}

	return torrentInfoJSON{
		Hash:             strings.ToLower(ih.HexString()),
		Title:            title,
		Stat:             statCode,
		StatString:       statStr,
		DownloadSpeed:    speedBps,
		ActivePeers:      stats.ActivePeers,
		TotalPeers:       stats.TotalPeers,
		ConnectedSeeders: stats.ConnectedSeeders,
		TorrentSize:      totalSize,
		PreloadedBytes:   preloaded,
		PreloadSize:      preloadSize,
		FileStats:        filesJSON,
	}
}

func (s *coreServer) handleStream(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	rawLink := strings.TrimSpace(q.Get("link"))
	if rawLink == "" {
		http.Error(w, "missing link parameter", http.StatusBadRequest)
		return
	}

	entry, err := s.addOrGetTorrent(r.Context(), rawLink, "")
	if err != nil {
		http.Error(w, err.Error(), http.StatusBadRequest)
		return
	}
	t := entry.t

	// Wait for metadata (GotInfo) respecting client disconnect / context cancellation
	if t.Info() == nil {
		waitCtx, cancel := context.WithTimeout(r.Context(), 45*time.Second)
		defer cancel()
		select {
		case <-t.GotInfo():
		case <-waitCtx.Done():
			http.Error(w, "torrent metadata timeout", http.StatusGatewayTimeout)
			return
		}
	}

	idxOneBased, _ := strconv.Atoi(q.Get("index"))
	file := selectTorrentFile(t, idxOneBased)
	if file == nil {
		http.Error(w, "no video file in torrent", http.StatusNotFound)
		return
	}

	// Webtor Warmup (&preload): prioritize Head + Tail metadata pieces within cache budget
	// and pin them in RAM LRU so future seeks never re-download container index metadata.
	if q.Has("preload") || q.Has("warmup") {
		s.handleWarmupPreload(w, r, entry, file)
		return
	}

	s.handleResponsiveRangeStream(w, r, entry, file)
}

func computeHeadTailPins(info *metainfo.Info, fileOffset, fileLen, cacheCap int64) (pinned []int, pinnedBytes int64) {
	if info == nil || info.PieceLength <= 0 || fileLen <= 0 {
		return nil, 0
	}
	numPieces := info.NumPieces()
	if numPieces <= 0 {
		return nil, 0
	}
	pieceLen := info.PieceLength
	firstPiece := int(fileOffset / pieceLen)
	lastPiece := int((fileOffset + fileLen - 1) / pieceLen)
	if firstPiece < 0 {
		firstPiece = 0
	}
	if lastPiece >= numPieces {
		lastPiece = numPieces - 1
	}
	if lastPiece < firstPiece {
		return nil, 0
	}

	// Guard against cache thrashing on large-piece 4K remuxes (8 MB+ pieces).
	if pieceLen >= 8*1024*1024 {
		p0Len := info.Piece(firstPiece).Length()
		pinned = append(pinned, firstPiece)
		pinnedBytes += p0Len
		if lastPiece > firstPiece {
			lastLen := info.Piece(lastPiece).Length()
			if cacheCap > 0 && pinnedBytes+lastLen <= cacheCap/2 {
				pinned = append(pinned, lastPiece)
				pinnedBytes += lastLen
			}
		}
		return pinned, pinnedBytes
	}

	maxPinBudget := cacheCap / 3
	p0Len := info.Piece(firstPiece).Length()
	pinned = append(pinned, firstPiece)
	pinnedBytes += p0Len

	if firstPiece+1 <= lastPiece {
		p1Len := info.Piece(firstPiece + 1).Length()
		if cacheCap <= 0 || pinnedBytes+p1Len <= maxPinBudget {
			pinned = append(pinned, firstPiece+1)
			pinnedBytes += p1Len
		}
	}
	if lastPiece > firstPiece && lastPiece != firstPiece+1 {
		lastLen := info.Piece(lastPiece).Length()
		if cacheCap <= 0 || pinnedBytes+lastLen <= maxPinBudget {
			pinned = append(pinned, lastPiece)
			pinnedBytes += lastLen
		}
	}
	return pinned, pinnedBytes
}

func computeStreamingMaxReadahead(maxCache, pinnedBytes int64) int64 {
	available := maxCache - pinnedBytes
	if available < 0 {
		available = 0
	}
	maxReadahead := maxCache / 2
	if availCap := available * 3 / 4; availCap < maxReadahead {
		maxReadahead = availCap
	}
	if maxReadahead > 64*1024*1024 {
		maxReadahead = 64 * 1024 * 1024
	}
	if maxReadahead < 4*1024*1024 {
		maxReadahead = 4 * 1024 * 1024
	}
	if available > 0 && maxReadahead > available {
		maxReadahead = available
	}
	return maxReadahead
}

func (s *coreServer) recordPinnedPieces(entry *torrentEntry, t *torrent.Torrent, info *metainfo.Info, fileOffset, fileLen int64) ([]int, int64) {
	pinned, pinnedBytes := computeHeadTailPins(info, fileOffset, fileLen, s.storage.Capacity())
	if len(pinned) == 0 {
		return nil, 0
	}
	s.storage.PinPieces(t.InfoHash(), pinned)
	entry.mu.Lock()
	entry.pinnedPieces = pinned
	entry.preloadSize = pinnedBytes
	entry.mu.Unlock()
	return pinned, pinnedBytes
}

func (s *coreServer) handleWarmupPreload(w http.ResponseWriter, _ *http.Request, entry *torrentEntry, f *torrent.File) {
	t := entry.t
	info := t.Info()
	if info == nil || info.PieceLength <= 0 {
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte("OK"))
		return
	}

	firstPiece := int(f.Offset() / info.PieceLength)
	lastPiece := int((f.Offset() + f.Length() - 1) / info.PieceLength)
	pinned, _ := s.recordPinnedPieces(entry, t, info, f.Offset(), f.Length())

	// Laser-focused Piece-0 warmup: blast Piece 0 first with PiecePriorityNow,
	// Piece 1 with PiecePriorityNext, and Tail with PiecePriorityReadahead.
	for _, idx := range pinned {
		switch idx {
		case firstPiece:
			t.Piece(idx).SetPriority(torrent.PiecePriorityNow)
		case firstPiece + 1:
			t.Piece(idx).SetPriority(torrent.PiecePriorityNext)
		default:
			if idx == lastPiece {
				t.Piece(idx).SetPriority(torrent.PiecePriorityReadahead)
			}
		}
	}

	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write([]byte("OK"))
}

func (s *coreServer) handleResponsiveRangeStream(w http.ResponseWriter, r *http.Request, entry *torrentEntry, f *torrent.File) {
	t := entry.t
	info := t.Info()
	pieceLen := int64(256 * 1024)
	if info != nil && info.PieceLength > 0 {
		pieceLen = info.PieceLength
	}

	isHead := r.Method == http.MethodHead
	isDownloadMode := r.URL.Query().Get("download") == "1" || r.URL.Query().Get("download") == "true"

	reqStartOffset := parseRangeStartOffset(r.Header.Get("Range"), f.Length())
	reqStartPiece := int((f.Offset() + reqStartOffset) / pieceLen)

	var pinnedBytes int64
	if !isHead {
		s.linger.CancelIfDistant(t.InfoHash(), reqStartPiece, 4)
		if reqStartOffset < f.Length() {
			s.storage.UpdatePlayhead(t.InfoHash(), reqStartPiece)
		}
		if !isDownloadMode && reqStartOffset == 0 && info != nil && t.NumPieces() > 0 {
			_, pinnedBytes = s.recordPinnedPieces(entry, t, info, f.Offset(), f.Length())
		} else {
			entry.mu.Lock()
			pinnedBytes = entry.preloadSize
			entry.mu.Unlock()
		}
	}

	reader := f.NewReader()
	if !isDownloadMode {
		reader.SetResponsive()
	}

	maxCache := s.storage.Capacity()
	maxReadahead := computeStreamingMaxReadahead(maxCache, pinnedBytes)
	if isDownloadMode {
		dlReadahead := maxCache / 2
		if dlReadahead > 64*1024*1024 {
			dlReadahead = 64 * 1024 * 1024
		}
		if dlReadahead < 24*1024*1024 && maxCache >= 24*1024*1024 {
			dlReadahead = 24 * 1024 * 1024
		}
		reader.SetReadahead(dlReadahead)
	} else {
		// Ultra-responsive post-seek dynamic SetReadaheadFunc:
		// Starts focused (4 MB) immediately after a seek/start, then ramps to maxReadahead!
		reader.SetReadaheadFunc(func(rc torrent.ReadaheadContext) int64 {
			contiguous := rc.CurrentPos - rc.ContiguousReadStartPos
			if contiguous < 0 {
				contiguous = 0
			}
			switch {
			case contiguous < 256*1024:
				if maxReadahead < 4*1024*1024 {
					return maxReadahead
				}
				return 4 * 1024 * 1024
			case contiguous < 2*1024*1024:
				if maxReadahead < 12*1024*1024 {
					return maxReadahead
				}
				return 12 * 1024 * 1024
			case contiguous < 8*1024*1024:
				if maxReadahead < 24*1024*1024 {
					return maxReadahead
				}
				return 24 * 1024 * 1024
			default:
				return maxReadahead
			}
		})
	}

	tracked := &trackedReadSeeker{
		ctx:               r.Context(),
		reader:            reader,
		pos:               reqStartOffset,
		fileOffset:        f.Offset(),
		fileLen:           f.Length(),
		pieceLen:          pieceLen,
		ih:                t.InfoHash(),
		storage:           s.storage,
		trackState:        !isHead,
		lastPlayheadPiece: -1,
		activeReaderPiece: -1,
	}
	if !isHead && reqStartOffset < f.Length() {
		tracked.updatePlayhead(reqStartOffset)
	}

	defer func() {
		lastPos := tracked.lastPos()
		tracked.releaseReaderPin()
		_ = reader.Close()
		if !isHead && !isDownloadMode && lastPos >= 0 && lastPos < f.Length()-256*1024 {
			startP := int((f.Offset() + lastPos) / pieceLen)
			spanP := int((4*1024*1024 + pieceLen - 1) / pieceLen)
			if spanP < 2 {
				spanP = 2
			}
			s.linger.HoldWindow(t, startP, startP+spanP)
		}
	}()

	fileName := filepath.Base(f.DisplayPath())
	w.Header().Set("Content-Type", mimeForFileName(fileName))
	w.Header().Set("Accept-Ranges", "bytes")
	w.Header().Set("Cache-Control", "no-store")

	http.ServeContent(w, r, fileName, time.Time{}, tracked)
}

type trackedReadSeeker struct {
	ctx               context.Context
	reader            torrent.Reader
	mu                sync.Mutex
	pos               int64
	fileOffset        int64
	fileLen           int64
	pieceLen          int64
	ih                metainfo.Hash
	storage           *ramStorage
	trackState        bool
	lastPlayheadPiece int
	activeReaderPiece int
}

func (tr *trackedReadSeeker) updatePlayhead(filePos int64) {
	if !tr.trackState || tr.storage == nil || tr.pieceLen <= 0 || filePos < 0 {
		return
	}
	if tr.fileLen > 0 && filePos >= tr.fileLen {
		return
	}
	pieceIdx := int((tr.fileOffset + filePos) / tr.pieceLen)

	tr.mu.Lock()
	if pieceIdx == tr.lastPlayheadPiece {
		tr.mu.Unlock()
		return
	}
	prevActive := tr.activeReaderPiece
	tr.lastPlayheadPiece = pieceIdx
	tr.activeReaderPiece = pieceIdx
	tr.mu.Unlock()

	tr.storage.PinReader(tr.ih, pieceIdx, pieceIdx)
	if prevActive >= 0 && prevActive != pieceIdx {
		tr.storage.UnpinReader(tr.ih, prevActive, prevActive)
	}
	tr.storage.UpdatePlayhead(tr.ih, pieceIdx)
}

func (tr *trackedReadSeeker) releaseReaderPin() {
	tr.mu.Lock()
	prev := tr.activeReaderPiece
	tr.activeReaderPiece = -1
	tr.mu.Unlock()
	if prev >= 0 && tr.storage != nil {
		tr.storage.UnpinReader(tr.ih, prev, prev)
	}
}

func (tr *trackedReadSeeker) Read(p []byte) (int, error) {
	n, err := tr.reader.ReadContext(tr.ctx, p)
	if n > 0 {
		tr.mu.Lock()
		tr.pos += int64(n)
		curPos := tr.pos
		tr.mu.Unlock()
		tr.updatePlayhead(curPos)
	}
	return n, err
}

func (tr *trackedReadSeeker) Seek(offset int64, whence int) (int64, error) {
	pos, err := tr.reader.Seek(offset, whence)
	if err == nil {
		tr.mu.Lock()
		tr.pos = pos
		tr.mu.Unlock()
		// http.ServeContent calls Seek(0, io.SeekEnd) to learn file size on every request;
		// never treat SeekEnd/EOF probes as real playhead movement!
		if whence != io.SeekEnd && (tr.fileLen <= 0 || pos < tr.fileLen) {
			tr.updatePlayhead(pos)
		}
	}
	return pos, err
}

func (tr *trackedReadSeeker) lastPos() int64 {
	tr.mu.Lock()
	defer tr.mu.Unlock()
	return tr.pos
}

func selectTorrentFile(t *torrent.Torrent, indexOneBased int) *torrent.File {
	files := t.Files()
	if len(files) == 0 {
		return nil
	}
	if indexOneBased >= 1 && indexOneBased <= len(files) {
		return files[indexOneBased-1]
	}
	var best *torrent.File
	for _, f := range files {
		lower := strings.ToLower(f.DisplayPath())
		ext := strings.ToLower(filepath.Ext(lower))
		isSample := strings.Contains(lower, "sample") && f.Length() < 100*1024*1024
		if videoExtensions[ext] && !isSample {
			if best == nil || f.Length() > best.Length() {
				best = f
			}
		}
	}
	if best != nil {
		return best
	}
	best = files[0]
	for _, f := range files[1:] {
		if f.Length() > best.Length() {
			best = f
		}
	}
	return best
}

func writeFileAtomic(dst string, data []byte) error {
	dir := filepath.Dir(dst)
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return err
	}
	tmpFile, err := os.CreateTemp(dir, ".webtor-*.tmp")
	if err != nil {
		return err
	}
	tmpName := tmpFile.Name()
	cleanup := true
	defer func() {
		if cleanup {
			_ = os.Remove(tmpName)
		}
	}()
	if _, err := tmpFile.Write(data); err != nil {
		_ = tmpFile.Close()
		return err
	}
	if err := tmpFile.Chmod(0o644); err != nil {
		_ = tmpFile.Close()
		return err
	}
	if err := tmpFile.Close(); err != nil {
		return err
	}
	if err := os.Rename(tmpName, dst); err != nil {
		return err
	}
	cleanup = false
	return nil
}

func (s *coreServer) saveDiskCachedMetainfo(hexLower string, raw []byte) {
	if s.cacheDir == "" || len(raw) < 32 || len(hexLower) != 40 {
		return
	}
	sharedDir := filepath.Join(filepath.Dir(s.cacheDir), "torrent_files_v1")
	targets := []string{filepath.Clean(s.cacheDir)}
	if cleanShared := filepath.Clean(sharedDir); cleanShared != targets[0] {
		targets = append(targets, cleanShared)
	}
	for _, dir := range targets {
		dst := filepath.Join(dir, hexLower+".torrent")
		_ = writeFileAtomic(dst, raw)
	}
}

func loadSavedDHTNodes(path string) []string {
	if path == "" {
		return nil
	}
	raw, err := os.ReadFile(path)
	if err != nil || len(raw) == 0 {
		return nil
	}
	var parsed []string
	if err := json.Unmarshal(raw, &parsed); err != nil {
		return nil
	}
	seen := make(map[string]bool, len(parsed))
	out := make([]string, 0, len(parsed))
	for _, entry := range parsed {
		s := strings.TrimSpace(entry)
		host, portStr, err := net.SplitHostPort(s)
		if err != nil {
			continue
		}
		ip := net.ParseIP(host)
		port, err := strconv.Atoi(portStr)
		if ip == nil || ip.IsLoopback() || ip.IsUnspecified() || err != nil || port <= 0 || port > 65535 {
			continue
		}
		norm := net.JoinHostPort(ip.String(), portStr)
		if seen[norm] {
			continue
		}
		seen[norm] = true
		out = append(out, norm)
		if len(out) >= maxSavedDHTNodes {
			break
		}
	}
	return out
}

func (s *coreServer) maybeSaveDHTNodes(force bool) {
	if s.cacheDir == "" || s.client == nil {
		return
	}
	s.dhtSaveMu.Lock()
	if !force && !s.lastDHTSave.IsZero() && time.Since(s.lastDHTSave) < dhtSaveMinBackoff {
		s.dhtSaveMu.Unlock()
		return
	}
	s.lastDHTSave = time.Now()
	s.dhtSaveMu.Unlock()

	type nodeLister interface {
		Nodes() []krpc.NodeInfo
	}
	seen := make(map[string]bool, maxSavedDHTNodes)
	nodes := make([]string, 0, maxSavedDHTNodes)
	for _, ds := range s.client.DhtServers() {
		lister, ok := ds.(nodeLister)
		if !ok {
			continue
		}
		for _, ni := range lister.Nodes() {
			ip := ni.Addr.IP
			port := ni.Addr.Port
			if ip == nil || ip.IsLoopback() || ip.IsUnspecified() || port <= 0 || port > 65535 {
				continue
			}
			hp := net.JoinHostPort(ip.String(), strconv.Itoa(port))
			if seen[hp] {
				continue
			}
			seen[hp] = true
			nodes = append(nodes, hp)
			if len(nodes) >= maxSavedDHTNodes {
				break
			}
		}
		if len(nodes) >= maxSavedDHTNodes {
			break
		}
	}
	if len(nodes) == 0 {
		return
	}
	data, err := json.Marshal(nodes)
	if err != nil {
		return
	}
	_ = writeFileAtomic(filepath.Join(s.cacheDir, dhtNodesFileName), data)
}

func filterNewTrackers(trackers []string) []string {
	if len(trackers) == 0 {
		return nil
	}
	out := make([]string, 0, len(trackers))
	for _, tr := range trackers {
		if !verifiedTrackerSet[tr] {
			out = append(out, tr)
		}
	}
	return out
}

func parseInfoHash(raw string) (metainfo.Hash, bool) {
	s := strings.TrimSpace(raw)
	if s == "" {
		return metainfo.Hash{}, false
	}
	// 1) Prefer explicit btih:<40-hex> or exact 40-hex hash
	if m := hexHashRegex.FindStringSubmatch(s); len(m) >= 2 && len(m[1]) == 40 {
		return metainfo.NewHashFromHex(strings.ToLower(m[1])), true
	}
	// 2) Support 32-char Base32 magnet hashes (urn:btih:<32 base32 chars>)
	if m := base32HashRegex.FindStringSubmatch(s); len(m) >= 2 && len(m[1]) == 32 {
		decoded, err := base32.StdEncoding.WithPadding(base32.NoPadding).DecodeString(strings.ToUpper(m[1]))
		if err == nil && len(decoded) == 20 {
			var h metainfo.Hash
			copy(h[:], decoded)
			return h, true
		}
	}
	// 3) Fallback: any 40-char hex substring
	if m := anyHexHashRegex.FindString(s); len(m) == 40 {
		return metainfo.NewHashFromHex(strings.ToLower(m)), true
	}
	return metainfo.Hash{}, false
}

func extractMagnetTrackers(raw string) []string {
	trimmed := strings.TrimSpace(raw)
	if !strings.HasPrefix(strings.ToLower(trimmed), "magnet:") {
		return nil
	}
	seen := make(map[string]bool)
	var out []string
	addUnique := func(tr string) {
		tr = strings.TrimSpace(tr)
		if tr == "" || seen[tr] {
			return
		}
		lower := strings.ToLower(tr)
		if strings.HasPrefix(lower, "udp://") || strings.HasPrefix(lower, "http://") || strings.HasPrefix(lower, "https://") {
			seen[tr] = true
			out = append(out, tr)
		}
	}
	if u, err := url.Parse(trimmed); err == nil {
		for _, tr := range u.Query()["tr"] {
			addUnique(tr)
		}
	}
	for _, m := range rawTrParamRegex.FindAllStringSubmatch(trimmed, -1) {
		if len(m) >= 2 {
			if unesc, err := url.QueryUnescape(m[1]); err == nil {
				addUnique(unesc)
			} else {
				addUnique(m[1])
			}
		}
	}
	return out
}

func parseRangeStartOffset(rangeHdr string, fileLen int64) int64 {
	if !strings.HasPrefix(strings.ToLower(rangeHdr), "bytes=") {
		return 0
	}
	spec := strings.TrimSpace(strings.TrimPrefix(strings.ToLower(rangeHdr), "bytes="))
	if comma := strings.IndexByte(spec, ','); comma >= 0 {
		spec = spec[:comma]
	}
	parts := strings.SplitN(spec, "-", 2)
	if len(parts) == 2 {
		if start, err := strconv.ParseInt(strings.TrimSpace(parts[0]), 10, 64); err == nil && start >= 0 {
			if start >= fileLen && fileLen > 0 {
				return fileLen - 1
			}
			return start
		}
		if suffix, err := strconv.ParseInt(strings.TrimSpace(parts[1]), 10, 64); err == nil && suffix > 0 && fileLen > suffix {
			return fileLen - suffix
		}
	}
	return 0
}

func mimeForFileName(name string) string {
	switch strings.ToLower(filepath.Ext(name)) {
	case ".mp4", ".m4v":
		return "video/mp4"
	case ".webm":
		return "video/webm"
	case ".mov":
		return "video/quicktime"
	case ".avi":
		return "video/x-msvideo"
	case ".ts", ".m2ts":
		return "video/mp2t"
	default:
		return "video/x-matroska"
	}
}
