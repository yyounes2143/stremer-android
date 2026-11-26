package webtorengine

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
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

const engineVersionStr = "WebtorCore-anacrolix/1.0"

var (
	hexHashRegex = regexp.MustCompile(`(?i)([0-9a-f]{40})`)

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
		CacheSize:                64 * 1024 * 1024,
		ReaderReadAHead:          95,
		PreloadCache:             2,
		PreloadBuffer:            false,
		ResponsiveMode:           true,
		UseDisk:                  false,
		ConnectionsLimit:         100,
		RetrackersMode:           1,
		DownloadRateLimit:        0,
		UploadRateLimit:          0,
		DisableTCP:               false,
		DisableUTP:               false,
		DisableDHT:               false,
		DisablePEX:               false,
		DisableUPNP:              false,
		ForceEncrypt:             false,
		EnableIPv6:               false,
		TorrentDisconnectTimeout: 30,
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
	cfg.DisableIPv6 = true
	cfg.DisableWebtorrent = true
	cfg.DisableWebseeds = false
	cfg.NoDHT = false
	cfg.DisablePEX = false
	cfg.EstablishedConnsPerTorrent = sets.ConnectionsLimit
	cfg.HalfOpenConnsPerTorrent = 45
	cfg.NominalDialTimeout = 10 * time.Second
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

	mux := http.NewServeMux()
	mux.HandleFunc("/echo", srv.handleEcho)
	mux.HandleFunc("/settings", srv.handleSettings)
	mux.HandleFunc("/torrents", srv.handleTorrents)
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
		if updated.CacheSize > 192*1024*1024 {
			updated.CacheSize = 192 * 1024 * 1024
		}
		if updated.ConnectionsLimit < 40 {
			updated.ConnectionsLimit = 100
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
	}

	var t *torrent.Torrent
	var err error

	// Fast-Path: race public HTTPS .torrent metadata caches (~250ms vs 20s DHT!)
	if hasHash {
		if mi := fetchFastMetainfo(ctx, ih.HexString()); mi != nil {
			t, err = s.client.AddTorrent(mi)
		}
	}

	if t == nil {
		magnetURI := link
		if !strings.HasPrefix(strings.ToLower(magnetURI), "magnet:") {
			if !hasHash {
				return nil, errors.New("invalid magnet or infohash")
			}
			magnetURI = "magnet:?xt=urn:btih:" + ih.HexString()
		}
		t, err = s.client.AddMagnet(magnetURI)
		if err != nil {
			return nil, err
		}
	}

	t.AddTrackers(verifiedTrackers)
	if extraTrackers := extractMagnetTrackers(link); len(extraTrackers) > 0 {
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
		waitCtx, cancel := context.WithTimeout(r.Context(), 35*time.Second)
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

	headSpanPieces := int((2*1024*1024 + pieceLen - 1) / pieceLen)
	if headSpanPieces < 1 {
		headSpanPieces = 1
	}
	if headSpanPieces > 4 {
		headSpanPieces = 4
	}
	tailSpanPieces := int((1*1024*1024 + pieceLen - 1) / pieceLen)
	if tailSpanPieces < 1 {
		tailSpanPieces = 1
	}
	if tailSpanPieces > 2 {
		tailSpanPieces = 2
	}

	var pinned []int
	for i := firstPiece; i < firstPiece+headSpanPieces && i <= lastPiece; i++ {
		if p := t.Piece(i); p != nil {
			p.SetPriority(torrent.PiecePriorityHigh)
			pinned = append(pinned, i)
		}
	}
	for i := lastPiece; i > lastPiece-tailSpanPieces && i >= firstPiece; i-- {
		if p := t.Piece(i); p != nil {
			p.SetPriority(torrent.PiecePriorityHigh)
			pinned = append(pinned, i)
		}
	}
	s.storage.PinPieces(t.InfoHash(), pinned)

	entry.mu.Lock()
	entry.preloadSize = int64(len(pinned)) * pieceLen
	entry.mu.Unlock()

	// Briefly wait (max 850ms) for the very first chunk to hit RAM so playback starts on frame 1!
	warmReader := f.NewReader()
	warmReader.SetResponsive()
	warmReader.SetReadahead(2 * 1024 * 1024)
	defer warmReader.Close()

	warmCtx, cancel := context.WithTimeout(r.Context(), 850*time.Millisecond)
	defer cancel()

	probeBuf := make([]byte, 64*1024)
	n, _ := warmReader.ReadContext(warmCtx, probeBuf)
	if n > 0 {
		entry.mu.Lock()
		if int64(n) > entry.preloadBytes {
			entry.preloadBytes = int64(n)
		}
		entry.mu.Unlock()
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

	// Inspect incoming Range start offset to cancel distant Linger windows immediately!
	reqStartOffset := parseRangeStartOffset(r.Header.Get("Range"), f.Length())
	reqStartPiece := int((f.Offset() + reqStartOffset) / pieceLen)
	s.linger.CancelIfDistant(t.InfoHash(), reqStartPiece, 4)

	reader := f.NewReader()
	reader.SetResponsive()

	// Webtor-style dynamic SetReadaheadFunc:
	// Starts tight (3 MB) immediately after a seek so 100% of peer bandwidth converges on the seek
	// target piece first, then smoothly scales up to 20 MB (max 35% of RAM cache) during playback!
	maxCache := s.storage.Capacity()
	maxReadahead := maxCache * 35 / 100
	if maxReadahead < 6*1024*1024 {
		maxReadahead = 6 * 1024 * 1024
	}
	if maxReadahead > 24*1024*1024 {
		maxReadahead = 24 * 1024 * 1024
	}
	reader.SetReadaheadFunc(func(rc torrent.ReadaheadContext) int64 {
		contiguous := rc.CurrentPos - rc.ContiguousReadStartPos
		if contiguous < 0 {
			contiguous = 0
		}
		switch {
		case contiguous < 256*1024:
			return 3 * 1024 * 1024
		case contiguous < 2*1024*1024:
			return 6 * 1024 * 1024
		case contiguous < 8*1024*1024:
			return 12 * 1024 * 1024
		default:
			return maxReadahead
		}
	})

	tracked := &trackedReadSeeker{
		ctx:    r.Context(),
		reader: reader,
		pos:    reqStartOffset,
	}

	defer func() {
		lastPos := tracked.lastPos()
		_ = reader.Close()
		// Activate Webtor Linger grace window (20s) on the active playback neighborhood
		// unless this was a tiny EOF metadata probe!
		if lastPos >= 0 && lastPos < f.Length()-256*1024 {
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
	ctx    context.Context
	reader torrent.Reader
	mu     sync.Mutex
	pos    int64
}

func (tr *trackedReadSeeker) Read(p []byte) (int, error) {
	n, err := tr.reader.ReadContext(tr.ctx, p)
	if n > 0 {
		tr.mu.Lock()
		tr.pos += int64(n)
		tr.mu.Unlock()
	}
	return n, err
}

func (tr *trackedReadSeeker) Seek(offset int64, whence int) (int64, error) {
	pos, err := tr.reader.Seek(offset, whence)
	if err == nil {
		tr.mu.Lock()
		tr.pos = pos
		tr.mu.Unlock()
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

func parseInfoHash(raw string) (metainfo.Hash, bool) {
	m := hexHashRegex.FindString(strings.TrimSpace(raw))
	if len(m) != 40 {
		return metainfo.Hash{}, false
	}
	return metainfo.NewHashFromHex(strings.ToLower(m)), true
}

func extractMagnetTrackers(raw string) []string {
	if !strings.HasPrefix(strings.ToLower(strings.TrimSpace(raw)), "magnet:") {
		return nil
	}
	u, err := url.Parse(raw)
	if err != nil {
		return nil
	}
	var out []string
	for _, tr := range u.Query()["tr"] {
		tr = strings.TrimSpace(tr)
		if tr != "" {
			out = append(out, tr)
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
