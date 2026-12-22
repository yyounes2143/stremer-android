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
	Timeout: 3200 * time.Millisecond,
	Transport: &http.Transport{
		DialContext:         androidDialContext,
		ForceAttemptHTTP2:   true,
		TLSHandshakeTimeout: 2500 * time.Millisecond,
		MaxIdleConns:        16,
		MaxIdleConnsPerHost: 4,
		IdleConnTimeout:     30 * time.Second,
	},
}

type fetchedMetainfo struct {
	mi  *metainfo.MetaInfo
	raw []byte
}

func metadataMirrorsForHash(hexHash string) []string {
	upper := strings.ToUpper(strings.TrimSpace(hexHash))
	return []string{
		"https://itorrents.org/torrent/" + upper + ".torrent",
		"https://btcache.me/torrent/" + upper,
		"https://torrage.info/torrent.php?h=" + upper,
		"https://watercache.libertycorp.org/get/" + upper + "/file.torrent",
	}
}

// fetchFastMetainfo races public HTTPS .torrent metadata caches in parallel.
// When a torrent is cached, this resolves ALL file names, sizes, and piece hashes in ~250ms
// instead of waiting for mobile DHT + peer ut_metadata exchange!
func fetchFastMetainfo(parentCtx context.Context, hexHash string) *fetchedMetainfo {
	clean := strings.TrimSpace(hexHash)
	if len(clean) != 40 {
		return nil
	}
	lower := strings.ToLower(clean)
	expectedHash := metainfo.NewHashFromHex(lower)
	mirrors := metadataMirrorsForHash(clean)

	ctx, cancel := context.WithTimeout(parentCtx, 3200*time.Millisecond)
	defer cancel()

	resCh := make(chan *fetchedMetainfo, len(mirrors))
	for _, u := range mirrors {
		mirrorURL := u
		go func() {
			resCh <- downloadAndVerifyMetainfo(ctx, mirrorURL, expectedHash)
		}()
	}

	for i := 0; i < len(mirrors); i++ {
		select {
		case res := <-resCh:
			if res != nil {
				cancel()
				return res
			}
		case <-ctx.Done():
			return nil
		}
	}
	return nil
}

func downloadAndVerifyMetainfo(ctx context.Context, mirrorURL string, expectedHash metainfo.Hash) *fetchedMetainfo {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, mirrorURL, nil)
	if err != nil {
		return nil
	}
	req.Header.Set("User-Agent", "Mozilla/5.0 (Linux; Android 14) StreamerWebtorCore/2.1")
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
	if err != nil {
		return nil
	}
	trimmed := bytes.TrimSpace(raw)
	if len(trimmed) < 32 {
		return nil
	}
	if trimmed[0] != 'd' || trimmed[len(trimmed)-1] != 'e' {
		return nil
	}

	mi, err := metainfo.Load(bytes.NewReader(trimmed))
	if err != nil || mi == nil {
		return nil
	}
	if mi.HashInfoBytes() != expectedHash {
		return nil
	}
	return &fetchedMetainfo{mi: mi, raw: trimmed}
}
