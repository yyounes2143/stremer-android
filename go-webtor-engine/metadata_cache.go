package webtorengine

import (
	"bytes"
	"context"
	"io"
	"net/http"
	"strings"
	"time"

	"github.com/anacrolix/torrent/metainfo"
)

const maxTorrentMetaBytes = 12 * 1024 * 1024

var metaFastHTTPClient = &http.Client{
	Timeout: 2200 * time.Millisecond,
}

// fetchFastMetainfo races public HTTPS .torrent metadata caches in parallel (strict 2.0s budget).
// When a torrent is cached, this resolves ALL file names, sizes, and piece hashes in ~250ms
// instead of waiting 15–30 seconds for mobile DHT + peer ut_metadata exchange!
func fetchFastMetainfo(parentCtx context.Context, hexHash string) *metainfo.MetaInfo {
	clean := strings.TrimSpace(hexHash)
	if len(clean) != 40 {
		return nil
	}
	upper := strings.ToUpper(clean)
	lower := strings.ToLower(clean)
	expectedHash := metainfo.NewHashFromHex(lower)

	mirrors := []string{
		"https://itorrents.org/torrent/" + upper + ".torrent",
		"https://btcache.me/torrent/" + upper,
		"https://torrage.info/torrent.php?h=" + upper,
		"https://itorrents.org/torrent/" + lower + ".torrent",
	}

	ctx, cancel := context.WithTimeout(parentCtx, 2000*time.Millisecond)
	defer cancel()

	resCh := make(chan *metainfo.MetaInfo, len(mirrors))
	for _, u := range mirrors {
		mirrorURL := u
		go func() {
			mi := downloadAndVerifyMetainfo(ctx, mirrorURL, expectedHash)
			resCh <- mi
		}()
	}

	for i := 0; i < len(mirrors); i++ {
		select {
		case mi := <-resCh:
			if mi != nil {
				cancel()
				return mi
			}
		case <-ctx.Done():
			return nil
		}
	}
	return nil
}

func downloadAndVerifyMetainfo(ctx context.Context, mirrorURL string, expectedHash metainfo.Hash) *metainfo.MetaInfo {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, mirrorURL, nil)
	if err != nil {
		return nil
	}
	req.Header.Set("User-Agent", "Mozilla/5.0 (Linux; Android 14) StreamerWebtorCore/1.0")
	req.Header.Set("Accept", "application/x-bittorrent, application/octet-stream, */*")

	resp, err := metaFastHTTPClient.Do(req)
	if err != nil {
		return nil
	}
	defer resp.Body.Close()

	if resp.StatusCode != http.StatusOK {
		return nil
	}
	ct := strings.ToLower(resp.Header.Get("Content-Type"))
	if strings.Contains(ct, "text/html") {
		return nil
	}

	raw, err := io.ReadAll(io.LimitReader(resp.Body, maxTorrentMetaBytes))
	if err != nil || len(raw) < 32 {
		return nil
	}
	if raw[0] != 'd' || raw[len(raw)-1] != 'e' {
		return nil
	}

	mi, err := metainfo.Load(bytes.NewReader(raw))
	if err != nil || mi == nil {
		return nil
	}
	if mi.HashInfoBytes() != expectedHash {
		return nil
	}
	return mi
}
