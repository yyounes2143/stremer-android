package webtorengine

import (
	"bytes"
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

	// Test POST /settings set + get
	setPayload := `{"action":"set","sets":{"CacheSize":83886080,"ResponsiveMode":true,"ConnectionsLimit":120}}`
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
	if got.CacheSize != 83886080 || !got.ResponsiveMode || got.ConnectionsLimit != 120 {
		t.Fatalf("unexpected settings roundtrip: %+v", got)
	}
}
