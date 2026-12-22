package webtorengine

import (
	"bytes"
	"context"
	"crypto/sha1"
	"encoding/base32"
	"encoding/binary"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/anacrolix/torrent"
	"github.com/anacrolix/torrent/bencode"
	"github.com/anacrolix/torrent/metainfo"
)

func buildSyntheticMetainfo(t *testing.T, pieceLength int64, totalLen int64) (*metainfo.MetaInfo, []byte) {
	t.Helper()
	numPieces := int((totalLen + pieceLength - 1) / pieceLength)
	pieces := make([]byte, numPieces*sha1.Size)
	for i := 0; i < numPieces; i++ {
		h := sha1.Sum([]byte{byte(i), byte(i >> 8)})
		copy(pieces[i*sha1.Size:], h[:])
	}
	info := metainfo.Info{
		Name:        "test_video.mkv",
		PieceLength: pieceLength,
		Length:      totalLen,
		Pieces:      pieces,
	}
	infoBytes, err := bencode.Marshal(info)
	if err != nil {
		t.Fatalf("bencode info failed: %v", err)
	}
	mi := &metainfo.MetaInfo{InfoBytes: infoBytes}
	var rawBuf bytes.Buffer
	if err := mi.Write(&rawBuf); err != nil {
		t.Fatalf("write metainfo failed: %v", err)
	}
	return mi, rawBuf.Bytes()
}

func TestRAMStorageLRUEvictionAndPinning(t *testing.T) {
	store := newRAMStorage(16 * 1024 * 1024)
	defer store.Close()

	store.mu.Lock()
	store.maxBytes = 4096
	store.mu.Unlock()

	ih := metainfo.NewHashFromHex("0123456789abcdef0123456789abcdef01234567")
	rt := &ramTorrent{
		store:  store,
		ih:     ih,
		pieces: make([]*ramPiece, 6),
	}
	for i := range rt.pieces {
		rt.pieces[i] = &ramPiece{torrent: rt, index: i, length: 1024}
	}
	store.mu.Lock()
	store.torrents[ih] = rt
	store.mu.Unlock()

	var evictedMu sync.Mutex
	var evicted []int
	store.SetOnEvict(func(_ metainfo.Hash, pieceIdx int) {
		evictedMu.Lock()
		evicted = append(evicted, pieceIdx)
		evictedMu.Unlock()
	})

	store.PinPieces(ih, []int{0, 5})
	data := bytes.Repeat([]byte{0xAB}, 1024)
	for _, idx := range []int{0, 5, 1, 2, 3, 4} {
		if _, err := rt.pieces[idx].WriteAt(data, 0); err != nil {
			t.Fatalf("WriteAt piece %d failed: %v", idx, err)
		}
		_ = rt.pieces[idx].MarkComplete()
	}

	if !rt.pieces[0].Completion().Complete {
		t.Fatalf("expected pinned head piece 0 to stay in RAM")
	}
	if !rt.pieces[5].Completion().Complete {
		t.Fatalf("expected pinned tail piece 5 to stay in RAM")
	}
	if rt.pieces[1].Completion().Complete {
		t.Fatalf("expected oldest unpinned piece 1 to be evicted by LRU")
	}
	// Synchronous onEvict should already have fired before WriteAt returned
	evictedMu.Lock()
	gotEvicted := append([]int(nil), evicted...)
	evictedMu.Unlock()
	if len(gotEvicted) == 0 || gotEvicted[0] != 1 {
		t.Fatalf("expected synchronous eviction callback for piece 1, got %v", gotEvicted)
	}
	if stored := store.BytesStored(ih, []int{0, 5}); stored != 2048 {
		t.Fatalf("expected BytesStored=2048 for pinned pieces 0+5, got %d", stored)
	}
}

func TestRAMStoragePass3ProtectsPinnedAndActiveReaders(t *testing.T) {
	store := newRAMStorage(16 * 1024 * 1024)
	defer store.Close()

	store.mu.Lock()
	store.maxBytes = 3072
	store.mu.Unlock()

	ih := metainfo.NewHashFromHex("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
	rt := &ramTorrent{
		store:  store,
		ih:     ih,
		pieces: make([]*ramPiece, 5),
	}
	for i := range rt.pieces {
		rt.pieces[i] = &ramPiece{torrent: rt, index: i, length: 1024}
	}
	store.mu.Lock()
	store.torrents[ih] = rt
	store.mu.Unlock()

	store.PinPieces(ih, []int{0})
	store.PinReader(ih, 1, 1)

	data := bytes.Repeat([]byte{0xCD}, 1024)
	for _, idx := range []int{0, 1, 2, 3} {
		if _, err := rt.pieces[idx].WriteAt(data, 0); err != nil {
			t.Fatalf("WriteAt %d failed: %v", idx, err)
		}
		_ = rt.pieces[idx].MarkComplete()
	}

	if !rt.pieces[1].Completion().Complete {
		t.Fatalf("expected active-reader piece 1 to NEVER be evicted")
	}
	if !rt.pieces[0].Completion().Complete {
		t.Fatalf("expected pinned piece 0 to survive when unpinned pieces can be evicted")
	}
	if rt.pieces[2].Completion().Complete {
		t.Fatalf("expected unpinned idle piece 2 to be evicted before pinned/active pieces")
	}

	// Pin piece 3 as well, shrink cap to 2048, and write piece 4: Pass 4 must evict pinned piece 0
	// while still protecting active-reader piece 1.
	store.PinPieces(ih, []int{3})
	store.mu.Lock()
	store.maxBytes = 2048
	store.mu.Unlock()
	if _, err := rt.pieces[4].WriteAt(data, 0); err != nil {
		t.Fatalf("WriteAt 4 failed: %v", err)
	}
	_ = rt.pieces[4].MarkComplete()
	if rt.pieces[0].Completion().Complete {
		t.Fatalf("expected Pass 4 emergency guard to evict oldest idle pinned piece 0")
	}
	if !rt.pieces[1].Completion().Complete {
		t.Fatalf("expected active-reader piece 1 to survive even emergency Pass 4 eviction")
	}
	if !store.IsPinnedOrActive(ih, 1) {
		t.Fatalf("expected IsPinnedOrActive(1) == true")
	}
	store.UnpinReader(ih, 1, 1)
	if store.IsPinnedOrActive(ih, 1) {
		t.Fatalf("expected IsPinnedOrActive(1) == false after UnpinReader")
	}
}

func TestStartServerEchoAndSettings(t *testing.T) {
	dir := t.TempDir()
	port := 18955
	if err := StartServer(port, dir); err != nil {
		t.Fatalf("StartServer failed: %v", err)
	}
	defer StopServer()

	if !IsRunning() {
		t.Fatalf("expected IsRunning() == true")
	}

	client := &http.Client{Timeout: 3 * time.Second}
	resp, err := client.Get("http://127.0.0.1:18955/echo")
	if err != nil {
		t.Fatalf("GET /echo failed: %v", err)
	}
	body, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	if string(body) != EngineVersion() {
		t.Fatalf("unexpected /echo body: got %q want %q", string(body), EngineVersion())
	}

	setPayload := `{"action":"set","sets":{"CacheSize":234881024,"ResponsiveMode":true,"ConnectionsLimit":240,"UploadRateLimit":1024}}`
	resp2, err := client.Post("http://127.0.0.1:18955/settings", "application/json", bytes.NewBufferString(setPayload))
	if err != nil {
		t.Fatalf("POST /settings set failed: %v", err)
	}
	resp2.Body.Close()
	if resp2.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on /settings set, got %d", resp2.StatusCode)
	}

	resp3, err := client.Post("http://127.0.0.1:18955/settings", "application/json", bytes.NewBufferString(`{"action":"get"}`))
	if err != nil {
		t.Fatalf("POST /settings get failed: %v", err)
	}
	var got engineSettings
	if err := json.NewDecoder(resp3.Body).Decode(&got); err != nil {
		t.Fatalf("decode settings failed: %v", err)
	}
	resp3.Body.Close()
	if got.CacheSize != 234881024 || !got.ResponsiveMode || got.ConnectionsLimit != 240 || got.UploadRateLimit != 1024 {
		t.Fatalf("unexpected settings roundtrip: %+v", got)
	}
	globalMu.Lock()
	srv := globalServer
	globalMu.Unlock()
	if srv.storage.Capacity() != 234881024 {
		t.Fatalf("expected storage capacity updated to 234881024, got %d", srv.storage.Capacity())
	}
	if srv.uploadLimiter == nil || int(srv.uploadLimiter.Limit()) != 1024*1024 {
		t.Fatalf("expected uploadLimiter updated to 1024 KiB/s, got %v", srv.uploadLimiter)
	}
}

func TestAndroidDNSAndMagnetParsing(t *testing.T) {
	SetDNSServers("127.0.0.1, ::1, ::ffff:127.0.0.1, 0.0.0.0, ::, 192.168.1.1, 8.8.8.8:53")
	defer SetDNSServers("")

	servers := currentDNSServers()
	if len(servers) < 2 || servers[0] != "192.168.1.1:53" {
		t.Fatalf("expected 192.168.1.1:53 first with loopback/unspecified filtered out, got %v", servers)
	}
	for _, srv := range servers {
		if strings.Contains(srv, "127.0.0.1") || strings.Contains(srv, "0.0.0.0") || strings.Contains(srv, "[::1]") || strings.Contains(srv, "[::]") {
			t.Fatalf("unexpected filtered DNS server left in list: %s (all=%v)", srv, servers)
		}
	}

	hexHash := "0123456789abcdef0123456789abcdef01234567"
	h1, ok := parseInfoHash("magnet:?xt=urn:btih:" + hexHash + "&dn=Test+Movie&tr=udp%3A%2F%2Ftracker.opentrackr.org%3A1337%2Fannounce")
	if !ok || h1.HexString() != hexHash {
		t.Fatalf("hex magnet parse failed: ok=%v hash=%s", ok, h1.HexString())
	}

	b32Hash := base32.StdEncoding.WithPadding(base32.NoPadding).EncodeToString(h1[:])
	b32Magnet := "magnet:?xt=urn:btih:" + b32Hash + "&dn=Base32%20Movie"
	h2, ok := parseInfoHash(b32Magnet)
	if !ok || h2.HexString() != hexHash {
		t.Fatalf("base32 magnet parse failed: ok=%v got=%s want=%s", ok, h2.HexString(), hexHash)
	}

	messy := "magnet:?xt=urn:btih:" + hexHash + "&dn=My [1080p] Movie %ZZ&tr=udp://tracker.opentrackr.org:1337/announce"
	trackers := extractMagnetTrackers(messy)
	if len(trackers) == 0 || trackers[0] != "udp://tracker.opentrackr.org:1337/announce" {
		t.Fatalf("expected tracker extracted from messy magnet, got %v", trackers)
	}

	dir := t.TempDir()
	port := 18956
	if err := StartServer(port, dir); err != nil {
		t.Fatalf("StartServer failed: %v", err)
	}
	defer StopServer()

	client := &http.Client{Timeout: 5 * time.Second}
	addPayload, _ := json.Marshal(map[string]any{
		"action": "add",
		"link":   messy,
		"title":  "Messy Magnet",
	})
	resp, err := client.Post("http://127.0.0.1:18956/torrents", "application/json", bytes.NewReader(addPayload))
	if err != nil {
		t.Fatalf("POST /torrents add messy magnet failed: %v", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		b, _ := io.ReadAll(resp.Body)
		t.Fatalf("expected 200 adding messy magnet, got %d: %s", resp.StatusCode, string(b))
	}
	var info torrentInfoJSON
	if err := json.NewDecoder(resp.Body).Decode(&info); err != nil {
		t.Fatalf("decode torrent info failed: %v", err)
	}
	if info.Hash != hexHash {
		t.Fatalf("expected hash %s, got %s", hexHash, info.Hash)
	}
}

func TestDNSFailoverAndCaching(t *testing.T) {
	// Mock dead/SERVFAIL UDP DNS server
	badConn, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen bad udp failed: %v", err)
	}
	defer badConn.Close()
	var badHits atomic.Int32
	go func() {
		buf := make([]byte, 1500)
		for {
			n, addr, err := badConn.ReadFrom(buf)
			if err != nil {
				return
			}
			badHits.Add(1)
			if n >= 12 {
				resp := make([]byte, 12)
				copy(resp[0:2], buf[0:2])
				binary.BigEndian.PutUint16(resp[2:4], 0x8002) // QR=1, RCODE=SERVFAIL
				_, _ = badConn.WriteTo(resp, addr)
			}
		}
	}()

	// Mock healthy UDP DNS server returning A 93.184.216.34
	goodConn, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen good udp failed: %v", err)
	}
	defer goodConn.Close()
	var goodHits atomic.Int32
	go func() {
		buf := make([]byte, 1500)
		for {
			n, addr, err := goodConn.ReadFrom(buf)
			if err != nil {
				return
			}
			goodHits.Add(1)
			if n < 12 {
				continue
			}
			var out bytes.Buffer
			hdr := make([]byte, 12)
			copy(hdr[0:2], buf[0:2])
			binary.BigEndian.PutUint16(hdr[2:4], 0x8180) // QR=1, RD=1, RA=1, NOERROR
			binary.BigEndian.PutUint16(hdr[4:6], 1)      // QDCOUNT=1
			binary.BigEndian.PutUint16(hdr[6:8], 1)      // ANCOUNT=1
			out.Write(hdr)
			out.Write(buf[12:n]) // echo question
			// Answer: compression pointer to offset 12, A, IN, TTL=120, len=4, 93.184.216.34
			ans := []byte{
				0xC0, 0x0C,
				0x00, 0x01,
				0x00, 0x01,
				0x00, 0x00, 0x00, 0x78,
				0x00, 0x04,
				93, 184, 216, 34,
			}
			out.Write(ans)
			_, _ = goodConn.WriteTo(out.Bytes(), addr)
		}
	}()

	// Save & restore global DNS state
	dnsMu.Lock()
	savedAddrs := mergedDNSAddrs
	savedEntries := mergedDNSEntries
	savedCustom := customDNSList
	savedTimeout := dnsQueryUDPTimeout
	mergedDNSAddrs = []string{badConn.LocalAddr().String(), goodConn.LocalAddr().String()}
	mergedDNSEntries = []*dnsServerEntry{
		{addr: badConn.LocalAddr().String()},
		{addr: goodConn.LocalAddr().String()},
	}
	dnsQueryUDPTimeout = 300 * time.Millisecond
	dnsMu.Unlock()
	clearDNSCache()
	defer func() {
		dnsMu.Lock()
		mergedDNSAddrs = savedAddrs
		mergedDNSEntries = savedEntries
		customDNSList = savedCustom
		dnsQueryUDPTimeout = savedTimeout
		dnsMu.Unlock()
		clearDNSCache()
	}()

	ips, err := lookupIPsWithFailover(context.Background(), "example.test")
	if err != nil {
		t.Fatalf("expected failover lookup to succeed, got %v", err)
	}
	if len(ips) != 1 || ips[0].String() != "93.184.216.34" {
		t.Fatalf("unexpected resolved IP: %v", ips)
	}
	if badHits.Load() != 1 || goodHits.Load() != 1 {
		t.Fatalf("expected 1 bad hit + 1 good hit, got bad=%d good=%d", badHits.Load(), goodHits.Load())
	}

	// Second lookup MUST hit in-memory TTL cache with zero extra UDP packets
	ips2, err := lookupIPsWithFailover(context.Background(), "example.test")
	if err != nil || len(ips2) != 1 || ips2[0].String() != "93.184.216.34" {
		t.Fatalf("cached lookup failed: ips=%v err=%v", ips2, err)
	}
	if badHits.Load() != 1 || goodHits.Load() != 1 {
		t.Fatalf("expected cache hit with zero extra DNS queries, got bad=%d good=%d", badHits.Load(), goodHits.Load())
	}

	// Bad server must now be placed in cooldown behind healthy server
	ordered := orderedDNSEntries()
	if ordered[0].addr != goodConn.LocalAddr().String() {
		t.Fatalf("expected healthy DNS server rotated to front, got %s", ordered[0].addr)
	}
}

type fakeTorrentReader struct {
	torrent.Reader
	pos int64
	len int64
}

func (f *fakeTorrentReader) ReadContext(_ context.Context, p []byte) (int, error) {
	if f.pos >= f.len {
		return 0, io.EOF
	}
	n := len(p)
	if f.pos+int64(n) > f.len {
		n = int(f.len - f.pos)
	}
	f.pos += int64(n)
	return n, nil
}

func (f *fakeTorrentReader) Seek(offset int64, whence int) (int64, error) {
	switch whence {
	case io.SeekStart:
		f.pos = offset
	case io.SeekCurrent:
		f.pos += offset
	case io.SeekEnd:
		f.pos = f.len + offset
	}
	return f.pos, nil
}

func TestSeekEndDoesNotCorruptPlayheadAndReadDedup(t *testing.T) {
	store := newRAMStorage(16 * 1024 * 1024)
	defer store.Close()

	ih := metainfo.NewHashFromHex("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
	rt := &ramTorrent{
		store:  store,
		ih:     ih,
		pieces: make([]*ramPiece, 10),
	}
	for i := range rt.pieces {
		rt.pieces[i] = &ramPiece{torrent: rt, index: i, length: 1024}
	}
	store.mu.Lock()
	store.torrents[ih] = rt
	store.mu.Unlock()

	tr := &trackedReadSeeker{
		ctx:               context.Background(),
		reader:            &fakeTorrentReader{len: 10 * 1024},
		fileOffset:        0,
		fileLen:           10 * 1024,
		pieceLen:          1024,
		ih:                ih,
		storage:           store,
		trackState:        true,
		lastPlayheadPiece: -1,
		activeReaderPiece: -1,
	}

	// Simulate initial playhead at piece 2
	if _, err := tr.Seek(2048, io.SeekStart); err != nil {
		t.Fatalf("SeekStart failed: %v", err)
	}
	store.mu.RLock()
	ph := rt.playheadPiece
	store.mu.RUnlock()
	if ph != 2 {
		t.Fatalf("expected playheadPiece=2, got %d", ph)
	}

	// http.ServeContent calls Seek(0, io.SeekEnd) on every request/HEAD — must NOT jump playhead to EOF!
	if endPos, err := tr.Seek(0, io.SeekEnd); err != nil || endPos != 10*1024 {
		t.Fatalf("SeekEnd failed: end=%d err=%v", endPos, err)
	}
	store.mu.RLock()
	ph = rt.playheadPiece
	store.mu.RUnlock()
	if ph != 2 {
		t.Fatalf("SeekEnd corrupted playheadPiece to %d (want 2)", ph)
	}

	// Reads within the same piece keep active reader ref on piece 2 without double-pinning.
	if _, err := tr.Seek(2048, io.SeekStart); err != nil {
		t.Fatalf("SeekStart failed: %v", err)
	}
	buf := make([]byte, 256)
	_, _ = tr.Read(buf)
	_, _ = tr.Read(buf)
	store.mu.RLock()
	refs2 := rt.pieces[2].activeReaders
	store.mu.RUnlock()
	if refs2 != 1 {
		t.Fatalf("expected activeReaders=1 for piece 2 after repeated reads, got %d", refs2)
	}

	tr.releaseReaderPin()
	store.mu.RLock()
	refsAfter := rt.pieces[2].activeReaders
	store.mu.RUnlock()
	if refsAfter != 0 {
		t.Fatalf("expected activeReaders=0 after releaseReaderPin, got %d", refsAfter)
	}
}

func TestDropTorrentCancelsFastMetaNoZombie(t *testing.T) {
	dir := t.TempDir()
	store := newRAMStorage(16 * 1024 * 1024)
	defer store.Close()

	cfg := torrent.NewDefaultClientConfig()
	cfg.DefaultStorage = store
	cfg.DataDir = dir
	cfg.ListenPort = 0
	cfg.NoDHT = true
	cfg.DisablePEX = true
	cl, err := torrent.NewClient(cfg)
	if err != nil {
		t.Fatalf("NewClient failed: %v", err)
	}
	defer cl.Close()

	srv := &coreServer{
		cacheDir: dir,
		storage:  store,
		linger:   newLingerManager(20 * time.Second),
		client:   cl,
		entries:  make(map[metainfo.Hash]*torrentEntry),
	}

	mi, raw := buildSyntheticMetainfo(t, 16*1024, 32*1024)
	ih := mi.HashInfoBytes()

	mt, err := cl.AddMagnet("magnet:?xt=urn:btih:" + ih.HexString())
	if err != nil {
		t.Fatalf("AddMagnet failed: %v", err)
	}
	metaCtx, cancelMeta := context.WithCancel(context.Background())
	entry := &torrentEntry{
		t:          mt,
		cancelMeta: cancelMeta,
	}
	srv.entries[ih] = entry

	srv.dropTorrent(ih)
	if metaCtx.Err() == nil {
		t.Fatalf("expected dropTorrent to cancel fast-meta context")
	}
	if applied := srv.applyFetchedMetainfo(entry, ih, metaCtx, &fetchedMetainfo{mi: mi, raw: raw}); applied {
		t.Fatalf("expected applyFetchedMetainfo to reject dropped torrent")
	}
	if len(cl.Torrents()) != 0 {
		t.Fatalf("expected 0 zombie torrents in client, got %d", len(cl.Torrents()))
	}
}

func TestConcurrentSaveDiskCachedMetainfo(t *testing.T) {
	root := t.TempDir()
	cacheDir := filepath.Join(root, "webtor_cache")
	srv := &coreServer{cacheDir: cacheDir}
	_, raw := buildSyntheticMetainfo(t, 16*1024, 64*1024)
	hexHash := "cccccccccccccccccccccccccccccccccccccccc"

	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			srv.saveDiskCachedMetainfo(hexHash, raw)
		}()
	}
	wg.Wait()

	for _, dir := range []string{cacheDir, filepath.Join(root, "torrent_files_v1")} {
		dst := filepath.Join(dir, hexHash+".torrent")
		got, err := os.ReadFile(dst)
		if err != nil {
			t.Fatalf("expected saved torrent %s: %v", dst, err)
		}
		if !bytes.Equal(got, raw) {
			t.Fatalf("saved torrent bytes corrupted in %s", dst)
		}
		entries, _ := os.ReadDir(dir)
		for _, e := range entries {
			if strings.HasSuffix(e.Name(), ".tmp") {
				t.Fatalf("leftover temp file in %s: %s", dir, e.Name())
			}
		}
	}
}

func TestLingerPreservesPinnedPieces(t *testing.T) {
	dir := t.TempDir()
	store := newRAMStorage(16 * 1024 * 1024)
	defer store.Close()

	cfg := torrent.NewDefaultClientConfig()
	cfg.DefaultStorage = store
	cfg.DataDir = dir
	cfg.ListenPort = 0
	cfg.NoDHT = true
	cfg.DisablePEX = true
	cl, err := torrent.NewClient(cfg)
	if err != nil {
		t.Fatalf("NewClient failed: %v", err)
	}
	defer cl.Close()

	mi, _ := buildSyntheticMetainfo(t, 16*1024, 64*1024)
	tr, err := cl.AddTorrent(mi)
	if err != nil {
		t.Fatalf("AddTorrent failed: %v", err)
	}
	store.PinPieces(tr.InfoHash(), []int{0})
	tr.Piece(0).SetPriority(torrent.PiecePriorityNow)

	lm := newLingerManager(20 * time.Second)
	lm.SetCanClear(func(ih metainfo.Hash, pieceIdx int) bool {
		return !store.IsPinnedOrActive(ih, pieceIdx)
	})

	lm.HoldWindow(tr, 0, 2)
	if got := tr.Piece(0).State().Priority; got != torrent.PiecePriorityNow {
		t.Fatalf("expected HoldWindow to preserve pinned piece 0 priority Now, got %v", got)
	}
	lm.Cancel(tr.InfoHash())
	if got := tr.Piece(0).State().Priority; got != torrent.PiecePriorityNow {
		t.Fatalf("expected releaseEntryLocked to preserve pinned piece 0 priority Now, got %v", got)
	}
}

func TestComputeHeadTailPins4KRemuxAndPreloadSize(t *testing.T) {
	const mib = int64(1024 * 1024)
	// 16 MB piece size, 35 MB file -> pieces 0 (16 MB), 1 (16 MB), 2 (3 MB truncated!)
	mi, _ := buildSyntheticMetainfo(t, 16*mib, 35*mib)
	info, err := mi.UnmarshalInfo()
	if err != nil {
		t.Fatalf("UnmarshalInfo failed: %v", err)
	}
	pins, pinnedBytes := computeHeadTailPins(&info, 0, 35*mib, 64*mib)
	if len(pins) != 2 || pins[0] != 0 || pins[1] != 2 {
		t.Fatalf("expected 4K remux to pin only [0, 2], got %v", pins)
	}
	if pinnedBytes != 19*mib {
		t.Fatalf("expected exact pinnedBytes=19 MiB (16+3 truncated), got %d", pinnedBytes)
	}
	maxRA := computeStreamingMaxReadahead(64*mib, pinnedBytes)
	if pinnedBytes+maxRA > 64*mib {
		t.Fatalf("expected pinnedBytes+maxReadahead <= 64 MiB, got %d+%d", pinnedBytes, maxRA)
	}
}

func TestMetadataCacheTrimSpaceAndDedup(t *testing.T) {
	hash := "dddddddddddddddddddddddddddddddddddddddd"
	mirrors := metadataMirrorsForHash(hash)
	seenHost := make(map[string]bool)
	for _, u := range mirrors {
		if strings.Contains(u, "itorrents.org") {
			if seenHost["itorrents.org"] {
				t.Fatalf("duplicate itorrents.org mirror found: %v", mirrors)
			}
			seenHost["itorrents.org"] = true
		}
	}

	mi, raw := buildSyntheticMetainfo(t, 16*1024, 32*1024)
	withTrailingCRLF := append(append([]byte(nil), raw...), '\r', '\n')
	ts := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "application/x-bittorrent")
		_, _ = w.Write(withTrailingCRLF)
	}))
	defer ts.Close()

	got := downloadAndVerifyMetainfo(context.Background(), ts.URL, mi.HashInfoBytes())
	if got == nil {
		t.Fatalf("expected downloadAndVerifyMetainfo to accept valid .torrent with trailing CRLF")
	}
	if got.mi.HashInfoBytes() != mi.HashInfoBytes() {
		t.Fatalf("infohash mismatch")
	}
}
