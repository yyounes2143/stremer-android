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
	"time"

	"github.com/anacrolix/log"
	"github.com/anacrolix/torrent"
	"github.com/anacrolix/torrent/metainfo"
)

const engineVersionStr = "WebtorCore-anacrolix/3.0"

var (
	hexHashRegex    = regexp.MustCompile(`(?i)(?:btih:|^)([0-9a-f]{40})(?:[^0-9a-f]|$)`)
	anyHexHashRegex = regexp.MustCompile(`(?i)([0-9a-f]{40})`)
	base32HashRegex = regexp.MustCompile(`(?i)(?:btih:|^)([a-z2-7]{32})(?:[^a-z2-7]|$)`)
	rawTrParamRegex = regexp.MustCompile(`(?i)(?:^|[?&])tr=([^&\s]+)`)

	verifiedTrackers = [][]string{
		{
			"udp://tracker.opentrackr.org:1337/announce",
			"http://tracker.opentrackr.org:1337/announce",
			"https://tracker.opentrackr.org:443/announce",
			"udp://open.stealth.si:80/announce",
			"udp://tracker.torrent.eu.org:451/announce",
			"udp://exodus.desync.com:6969/announce",
			"udp://open.demonii.com:1337/announce",
			"udp://tracker.dler.org:6969/announce",
			"http://tracker.dler.org:6969/announce",
			"udp://explodie.org:6969/announce",
			"udp://tracker.filemail.com:6969/announce",
			"udp://tracker.nyaa.vc:6969/announce",
			"udp://tracker.bittor.pw:1337/announce",
			"udp://p4p.arenabg.com:1337/announce",
			"http://open.acgnxtracker.com:80/announce",
			"https://tracker.bt4g.com:443/announce",
		},
	}

	videoExtensions = map[string]bool{
		".mkv": true, ".mp4": true, ".avi": true, ".webm": true,
		".mov": true, ".m4v": true, ".ts": true, ".wmv": true,
	}
)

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
	preloadBytes int64
	preloadSize  int64
	mu           sync.Mutex
}

type coreServer struct {
	mu        sync.Mutex
	port      int
	cacheDir  string
	running   bool
	settings  engineSettings
	storage   *ramStorage
	linger    *lingerManager
	client    *torrent.Client
	httpSrv   *http.Server
	listener  net.Listener
	entries   map[metainfo.Hash]*torrentEntry
	entriesMu sync.RWMutex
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

	cfg := torrent.NewDefaultClientConfig()
	cfg.DefaultStorage = ramStore
	cfg.DataDir = cacheDir
	cfg.ListenPort = 0 // random ephemeral port avoids conflicts on Android
	cfg.NoUpload = false
	cfg.Seed = false
	cfg.DisableIPv6 = !sets.EnableIPv6
	cfg.NoDefaultPortForwarding = true
	cfg.DisableWebtorrent = true
	cfg.DisableWebseeds = false
	cfg.DisableTrackers = false
	cfg.NoDHT = false
	cfg.DisablePEX = false
	cfg.EstablishedConnsPerTorrent = sets.ConnectionsLimit
	cfg.HalfOpenConnsPerTorrent = 160
	cfg.NominalDialTimeout = 1500 * time.Millisecond
	cfg.DropMutuallyCompletePeers = true
	cfg.AcceptPeerConnections = true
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
		port:     port,
		cacheDir: cacheDir,
		running:  true,
		settings: sets,
		storage:  ramStore,
		linger:   linger,
		client:   btClient,
		listener: ln,
		entries:  make(map[metainfo.Hash]*torrentEntry),
	}

	// Notify anacrolix/torrent whenever a piece is evicted from the RAM ring cache
	// so rewind/seek re-downloads cleanly instead of hitting io.EOF!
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
		s.storage.SetCapacity(updated.CacheSize)
		s.mu.Unlock()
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
		if err := r.ParseMultipartForm(16 << 20); err != nil {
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

	mi, err := metainfo.Load(bytes.NewReader(rawBytes))
	if err != nil || mi == nil {
		http.Error(w, `{"error":"failed to decode torrent"}`, http.StatusBadRequest)
		return
	}

	entry, err := s.addOrGetMetainfo(mi, title)
	if err != nil {
		http.Error(w, fmt.Sprintf(`{"error":%q}`, err.Error()), http.StatusBadRequest)
		return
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
		mi, err := metainfo.Load(bytes.NewReader(raw))
		if err == nil && mi != nil && mi.HashInfoBytes() == ih {
			return mi
		}
	}
	return nil
}

func (s *coreServer) addOrGetTorrent(ctx context.Context, rawLink string, title string) (*torrentEntry, error) {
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

		// Tier-0 0ms disk cache hit from shared Kotlin TorrentFileCacheStore!
		if cachedMi := s.tryLoadDiskCachedMetainfo(ih); cachedMi != nil {
			entry, err := s.addOrGetMetainfo(cachedMi, title)
			if err == nil {
				if extraTrackers := extractMagnetTrackers(link); len(extraTrackers) > 0 {
					entry.t.AddTrackers([][]string{extraTrackers})
				}
				return entry, nil
			}
		}
	}

	var t *torrent.Torrent
	var err error

	// Zero-delay instant magnet registration: NEVER block waiting on public HTTPS .torrent mirrors
	// before connecting to trackers & DHT! Instead add the magnet immediately AND race HTTPS mirrors in parallel!
	magnetURI := link
	if !strings.HasPrefix(strings.ToLower(magnetURI), "magnet:") {
		if !hasHash {
			return nil, errors.New("invalid magnet or infohash")
		}
		magnetURI = "magnet:?xt=urn:btih:" + ih.HexString()
	}
	t, err = s.client.AddMagnet(magnetURI)
	if err != nil && hasHash {
		// Sanitized fallback for magnets with unescaped spaces, brackets, or hybrid v2 params
		cleanMagnet := "magnet:?xt=urn:btih:" + strings.ToLower(ih.HexString())
		t, err = s.client.AddMagnet(cleanMagnet)
	}
	if err != nil {
		return nil, err
	}

	t.AddTrackers(verifiedTrackers)
	if extraTrackers := extractMagnetTrackers(link); len(extraTrackers) > 0 {
		t.AddTrackers([][]string{extraTrackers})
	}

	// Parallel HTTPS `.torrent` fast-cache race + peer ut_metadata write-back into shared disk cache
	if hasHash && t.Info() == nil {
		hashHex := strings.ToLower(ih.HexString())
		go func(target *torrent.Torrent, hexStr string) {
			raceCtx, cancel := context.WithTimeout(context.Background(), 3500*time.Millisecond)
			defer cancel()
			if fetched := fetchFastMetainfo(raceCtx, hexStr); fetched != nil {
				if target.Info() == nil {
					_, _ = s.client.AddTorrent(fetched.mi)
				}
				s.saveDiskCachedMetainfo(hexStr, fetched.raw)
			}
		}(t, hashHex)
		// Also persist peer-discovered ut_metadata to shared disk cache for 0ms future starts!
		go func(target *torrent.Torrent, hexStr string) {
			timer := time.NewTimer(90 * time.Second)
			defer timer.Stop()
			select {
			case <-target.GotInfo():
				mi := target.Metainfo()
				var buf bytes.Buffer
				if err := mi.Write(&buf); err == nil && buf.Len() >= 32 {
					s.saveDiskCachedMetainfo(hexStr, buf.Bytes())
				}
			case <-target.Closed():
			case <-timer.C:
			}
		}(t, hashHex)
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

	s.entriesMu.Lock()
	if prev, exists := s.entries[resolvedHash]; exists {
		s.entriesMu.Unlock()
		return prev, nil
	}
	s.entries[resolvedHash] = entry
	s.entriesMu.Unlock()

	return entry, nil
}

func (s *coreServer) dropTorrent(ih metainfo.Hash) {
	s.linger.Cancel(ih)
	s.entriesMu.Lock()
	entry := s.entries[ih]
	delete(s.entries, ih)
	s.entriesMu.Unlock()

	if entry != nil && entry.t != nil {
		entry.t.Drop()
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
	preloaded := entry.preloadBytes
	preloadSize := entry.preloadSize
	title := entry.title
	entry.mu.Unlock()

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
		Hash:             strings.ToLower(t.InfoHash().HexString()),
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

	// Webtor Warmup (&preload): mark Head (~2.5MB) + Tail (~1MB for MKV Cues / MP4 moov)
	// with PiecePriorityHigh AND pin them in RAM LRU so future seeks never re-download metadata!
	if q.Has("preload") || q.Has("warmup") {
		s.handleWarmupPreload(w, r, entry, file)
		return
	}

	// Webtor web_seeder.go + linger.go: Responsive reader + dynamic ReadaheadFunc + Range serving
	s.handleResponsiveRangeStream(w, r, entry, file)
}

func (s *coreServer) handleWarmupPreload(w http.ResponseWriter, r *http.Request, entry *torrentEntry, f *torrent.File) {
	t := entry.t
	info := t.Info()
	if info == nil || info.PieceLength <= 0 {
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte("OK"))
		return
	}

	pieceLen := info.PieceLength
	fileOffset := f.Offset()
	fileLen := f.Length()
	numPieces := t.NumPieces()

	firstPiece := int(fileOffset / pieceLen)
	lastPiece := int((fileOffset + fileLen - 1) / pieceLen)
	if firstPiece < 0 {
		firstPiece = 0
	}
	if lastPiece >= numPieces {
		lastPiece = numPieces - 1
	}

	// Laser-focused Piece-0 warmup: give Piece 0 PiecePriorityNow so 100% of peer bandwidth blasts Piece 0
	// first instead of splitting slots equally across 6 head+tail pieces!
	var pinned []int
	if firstPiece >= 0 && firstPiece < numPieces {
		t.Piece(firstPiece).SetPriority(torrent.PiecePriorityNow)
		pinned = append(pinned, firstPiece)
	}
	if firstPiece+1 <= lastPiece && firstPiece+1 < numPieces {
		t.Piece(firstPiece + 1).SetPriority(torrent.PiecePriorityNext)
		pinned = append(pinned, firstPiece+1)
	}
	if lastPiece > firstPiece && lastPiece < numPieces {
		t.Piece(lastPiece).SetPriority(torrent.PiecePriorityReadahead)
		pinned = append(pinned, lastPiece)
	}
	s.storage.PinPieces(t.InfoHash(), pinned)

	entry.mu.Lock()
	entry.preloadSize = int64(len(pinned)) * pieceLen
	entry.mu.Unlock()

	// Non-competing warmup: Piece 0/1/Tail are already marked with PiecePriorityNow/Next/Readahead
	// and pinned in RAM LRU. Avoid opening a competing temporary reader that contends with the player!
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

	isDownloadMode := r.URL.Query().Get("download") == "1" || r.URL.Query().Get("download") == "true"

	// Inspect incoming Range start offset to cancel distant Linger windows immediately!
	reqStartOffset := parseRangeStartOffset(r.Header.Get("Range"), f.Length())
	reqStartPiece := int((f.Offset() + reqStartOffset) / pieceLen)
	s.linger.CancelIfDistant(t.InfoHash(), reqStartPiece, 4)
	s.storage.UpdatePlayhead(t.InfoHash(), reqStartPiece)

	// Auto-pin Piece 0 + Piece 1 + Tail on offset-0 playback starts so MKV Cues / MP4 moov
	// stay resident in RAM LRU even if the player opens /stream directly without /preload.
	if !isDownloadMode && reqStartOffset == 0 && info != nil && t.NumPieces() > 0 {
		numPieces := t.NumPieces()
		firstPiece := int(f.Offset() / pieceLen)
		lastPiece := int((f.Offset() + f.Length() - 1) / pieceLen)
		if firstPiece >= 0 && firstPiece < numPieces {
			var pinned []int
			pinned = append(pinned, firstPiece)
			if firstPiece+1 <= lastPiece && firstPiece+1 < numPieces {
				pinned = append(pinned, firstPiece+1)
			}
			if lastPiece > firstPiece && lastPiece < numPieces {
				pinned = append(pinned, lastPiece)
			}
			s.storage.PinPieces(t.InfoHash(), pinned)
		}
	}

	reader := f.NewReader()
	if !isDownloadMode {
		reader.SetResponsive()
	}

	maxCache := s.storage.Capacity()
	maxReadahead := maxCache * 50 / 100
	if maxReadahead < 12*1024*1024 {
		maxReadahead = 12 * 1024 * 1024
	}
	if maxReadahead > 64*1024*1024 {
		maxReadahead = 64 * 1024 * 1024
	}
	if isDownloadMode {
		// Bulk download mode (&download=1): immediate wide sequential pipeline (24..64 MB)
		// to saturate all seeders from byte 0 without tiny seek-throttled readahead!
		dlReadahead := maxReadahead
		if dlReadahead < 24*1024*1024 {
			dlReadahead = 24 * 1024 * 1024
		}
		reader.SetReadahead(dlReadahead)
	} else {
		// Ultra-responsive post-seek dynamic SetReadaheadFunc:
		// Starts focused (4 MB) immediately after a seek/start, then ramps rapidly to 64 MB!
		reader.SetReadaheadFunc(func(rc torrent.ReadaheadContext) int64 {
			contiguous := rc.CurrentPos - rc.ContiguousReadStartPos
			if contiguous < 0 {
				contiguous = 0
			}
			switch {
			case contiguous < 256*1024:
				return 4 * 1024 * 1024
			case contiguous < 2*1024*1024:
				return 12 * 1024 * 1024
			case contiguous < 8*1024*1024:
				return 24 * 1024 * 1024
			default:
				return maxReadahead
			}
		})
	}

	tracked := &trackedReadSeeker{
		ctx:        r.Context(),
		reader:     reader,
		pos:        reqStartOffset,
		fileOffset: f.Offset(),
		pieceLen:   pieceLen,
		ih:         t.InfoHash(),
		storage:    s.storage,
	}

	defer func() {
		lastPos := tracked.lastPos()
		_ = reader.Close()
		// Activate Webtor Linger grace window (20s) on the active playback neighborhood
		// (skipped in bulk download mode or tiny EOF metadata probes).
		if !isDownloadMode && lastPos >= 0 && lastPos < f.Length()-256*1024 {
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
	ctx        context.Context
	reader     torrent.Reader
	mu         sync.Mutex
	pos        int64
	fileOffset int64
	pieceLen   int64
	ih         metainfo.Hash
	storage    *ramStorage
}

func (tr *trackedReadSeeker) Read(p []byte) (int, error) {
	n, err := tr.reader.ReadContext(tr.ctx, p)
	if n > 0 {
		tr.mu.Lock()
		tr.pos += int64(n)
		curPos := tr.pos
		tr.mu.Unlock()
		if tr.storage != nil && tr.pieceLen > 0 {
			tr.storage.UpdatePlayhead(tr.ih, int((tr.fileOffset+curPos)/tr.pieceLen))
		}
	}
	return n, err
}

func (tr *trackedReadSeeker) Seek(offset int64, whence int) (int64, error) {
	pos, err := tr.reader.Seek(offset, whence)
	if err == nil {
		tr.mu.Lock()
		tr.pos = pos
		tr.mu.Unlock()
		if tr.storage != nil && tr.pieceLen > 0 {
			tr.storage.UpdatePlayhead(tr.ih, int((tr.fileOffset+pos)/tr.pieceLen))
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

func (s *coreServer) saveDiskCachedMetainfo(hexLower string, raw []byte) {
	if s.cacheDir == "" || len(raw) < 32 || len(hexLower) != 40 {
		return
	}
	targets := []string{
		s.cacheDir,
		filepath.Join(filepath.Dir(s.cacheDir), "torrent_files_v1"),
	}
	for _, dir := range targets {
		if err := os.MkdirAll(dir, 0o755); err != nil {
			continue
		}
		dst := filepath.Join(dir, hexLower+".torrent")
		tmp := dst + ".tmp"
		if err := os.WriteFile(tmp, raw, 0o644); err == nil {
			_ = os.Rename(tmp, dst)
		}
	}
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
	// Fallback regex scan for malformed/unescaped magnet URIs where url.Parse failed or skipped params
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
