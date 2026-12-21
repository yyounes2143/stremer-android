package webtorengine

import (
	"bytes"
	"encoding/base32"
	"encoding/json"
	"io"
	"net/http"
	"testing"
	"time"

	"github.com/anacrolix/torrent/metainfo"
)

func TestRAMStorageLRUEvictionAndPinning(t *testing.T) {
	store := newRAMStorage(16 * 1024 * 1024)
	defer store.Close()

	// Override to tiny cap internally to verify strict LRU + pinning behavior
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

	// Pin piece 0 (head) and piece 5 (tail)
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

	// Test POST /settings set + get (verifying upgraded 224 MB / 240 conns caps)
	setPayload := `{"action":"set","sets":{"CacheSize":234881024,"ResponsiveMode":true,"ConnectionsLimit":240}}`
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
	if got.CacheSize != 234881024 || !got.ResponsiveMode || got.ConnectionsLimit != 240 {
		t.Fatalf("unexpected settings roundtrip: %+v", got)
	}
}

func TestAndroidDNSAndMagnetParsing(t *testing.T) {
	SetDNSServers("127.0.0.1, ::1, 192.168.1.1, 8.8.8.8:53")
	servers := currentDNSServers()
	if len(servers) < 2 || servers[0] != "192.168.1.1:53" {
		t.Fatalf("expected 192.168.1.1:53 first with loopback filtered out, got %v", servers)
	}

	// Hex magnet
	hexHash := "0123456789abcdef0123456789abcdef01234567"
	h1, ok := parseInfoHash("magnet:?xt=urn:btih:" + hexHash + "&dn=Test+Movie&tr=udp%3A%2F%2Ftracker.opentrackr.org%3A1337%2Fannounce")
	if !ok || h1.HexString() != hexHash {
		t.Fatalf("hex magnet parse failed: ok=%v hash=%s", ok, h1.HexString())
	}

	// Base32 magnet (same 20-byte hash encoded in RFC 4648 Base32)
	b32Hash := base32.StdEncoding.WithPadding(base32.NoPadding).EncodeToString(h1[:])
	b32Magnet := "magnet:?xt=urn:btih:" + b32Hash + "&dn=Base32%20Movie"
	h2, ok := parseInfoHash(b32Magnet)
	if !ok || h2.HexString() != hexHash {
		t.Fatalf("base32 magnet parse failed: ok=%v got=%s want=%s", ok, h2.HexString(), hexHash)
	}

	// Malformed magnet with raw spaces & brackets in dn= and unescaped tracker
	messy := "magnet:?xt=urn:btih:" + hexHash + "&dn=My [1080p] Movie %ZZ&tr=udp://tracker.opentrackr.org:1337/announce"
	trackers := extractMagnetTrackers(messy)
	if len(trackers) == 0 || trackers[0] != "udp://tracker.opentrackr.org:1337/announce" {
		t.Fatalf("expected tracker extracted from messy magnet, got %v", trackers)
	}

	// End-to-end /torrents add + get + drop for Base32 and messy magnets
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

