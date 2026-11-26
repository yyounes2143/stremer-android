package webtorengine

import (
	"container/list"
	"context"
	"io"
	"sync"

	"github.com/anacrolix/torrent/metainfo"
	"github.com/anacrolix/torrent/storage"
)

// ramStorage implements anacrolix/torrent storage.ClientImpl using a bounded 100% RAM LRU ring cache.
//
// Zero flash/disk wear on Android, instant eviction of played pieces behind the playhead,
// and explicit pinning for Head + Tail metadata pieces (MKV Cues / MP4 moov) so seeks never
// re-download container index metadata.
type ramStorage struct {
	mu       sync.Mutex
	maxBytes int64
	curBytes int64
	lru      *list.List // front = most recently used, back = least recently used
	torrents map[metainfo.Hash]*ramTorrent
}

func newRAMStorage(maxBytes int64) *ramStorage {
	if maxBytes < 16*1024*1024 {
		maxBytes = 64 * 1024 * 1024
	}
	return &ramStorage{
		maxBytes: maxBytes,
		lru:      list.New(),
		torrents: make(map[metainfo.Hash]*ramTorrent),
	}
}

func (s *ramStorage) SetCapacity(maxBytes int64) {
	if maxBytes < 16*1024*1024 {
		maxBytes = 16 * 1024 * 1024
	}
	if maxBytes > 256*1024*1024 {
		maxBytes = 256 * 1024 * 1024
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	s.maxBytes = maxBytes
	s.evictLocked(nil)
}

func (s *ramStorage) Capacity() int64 {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.maxBytes
}

func (s *ramStorage) PinPieces(ih metainfo.Hash, indices []int) {
	s.mu.Lock()
	defer s.mu.Unlock()
	rt, ok := s.torrents[ih]
	if !ok {
		return
	}
	for _, idx := range indices {
		if idx >= 0 && idx < len(rt.pieces) {
			rt.pieces[idx].pinned = true
		}
	}
}

func (s *ramStorage) OpenTorrent(_ context.Context, info *metainfo.Info, infoHash metainfo.Hash) (storage.TorrentImpl, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	if existing, ok := s.torrents[infoHash]; ok && len(existing.pieces) == info.NumPieces() {
		return existing.toStorageImpl(), nil
	}

	rt := &ramTorrent{
		store:  s,
		ih:     infoHash,
		pieces: make([]*ramPiece, info.NumPieces()),
	}
	for i := 0; i < info.NumPieces(); i++ {
		rt.pieces[i] = &ramPiece{
			torrent: rt,
			index:   i,
			length:  info.Piece(i).Length(),
		}
	}
	s.torrents[infoHash] = rt
	return rt.toStorageImpl(), nil
}

func (s *ramStorage) Close() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	for ih, rt := range s.torrents {
		rt.clearAllLocked()
		delete(s.torrents, ih)
	}
	s.lru.Init()
	s.curBytes = 0
	return nil
}

func (s *ramStorage) evictLocked(protect *ramPiece) {
	if s.curBytes <= s.maxBytes {
		return
	}
	// Pass 1: evict unpinned oldest pieces
	for e := s.lru.Back(); e != nil && s.curBytes > s.maxBytes; {
		prev := e.Prev()
		p := e.Value.(*ramPiece)
		if p != protect && !p.pinned {
			s.evictPieceLocked(p)
		}
		e = prev
	}
	// Pass 2 (emergency OOM guard): if still over budget, evict any oldest piece except current
	for e := s.lru.Back(); e != nil && s.curBytes > s.maxBytes; {
		prev := e.Prev()
		p := e.Value.(*ramPiece)
		if p != protect {
			s.evictPieceLocked(p)
		}
		e = prev
	}
}

func (s *ramStorage) evictPieceLocked(p *ramPiece) {
	if p.lruElem != nil {
		s.lru.Remove(p.lruElem)
		p.lruElem = nil
	}
	if p.data != nil {
		s.curBytes -= int64(len(p.data))
		if s.curBytes < 0 {
			s.curBytes = 0
		}
		p.data = nil
	}
	p.complete = false
}

func (s *ramStorage) touchLocked(p *ramPiece) {
	if p.lruElem != nil {
		s.lru.MoveToFront(p.lruElem)
	} else {
		p.lruElem = s.lru.PushFront(p)
	}
}

type ramTorrent struct {
	store  *ramStorage
	ih     metainfo.Hash
	pieces []*ramPiece
}

func (rt *ramTorrent) toStorageImpl() storage.TorrentImpl {
	return storage.TorrentImpl{
		Piece: func(p metainfo.Piece) storage.PieceImpl {
			idx := p.Index()
			if idx >= 0 && idx < len(rt.pieces) {
				return rt.pieces[idx]
			}
			return &ramPiece{torrent: rt, index: idx, length: p.Length()}
		},
		Close: func() error {
			rt.store.mu.Lock()
			defer rt.store.mu.Unlock()
			rt.clearAllLocked()
			delete(rt.store.torrents, rt.ih)
			return nil
		},
	}
}

func (rt *ramTorrent) clearAllLocked() {
	for _, p := range rt.pieces {
		rt.store.evictPieceLocked(p)
	}
}

type ramPiece struct {
	torrent  *ramTorrent
	index    int
	length   int64
	data     []byte
	complete bool
	pinned   bool
	lruElem  *list.Element
}

func (p *ramPiece) ReadAt(b []byte, off int64) (int, error) {
	s := p.torrent.store
	s.mu.Lock()
	defer s.mu.Unlock()

	if p.data == nil || off < 0 || off >= int64(len(p.data)) {
		return 0, io.EOF
	}
	s.touchLocked(p)
	n := copy(b, p.data[off:])
	if n < len(b) {
		return n, io.EOF
	}
	return n, nil
}

func (p *ramPiece) WriteAt(b []byte, off int64) (int, error) {
	s := p.torrent.store
	s.mu.Lock()
	defer s.mu.Unlock()

	if off < 0 {
		return 0, io.ErrShortWrite
	}
	if p.data == nil {
		allocLen := p.length
		if need := off + int64(len(b)); need > allocLen {
			allocLen = need
		}
		if allocLen <= 0 {
			return 0, nil
		}
		// Evict before allocating so RAM stays tightly bounded on low-memory phones
		s.curBytes += allocLen
		s.evictLocked(p)
		p.data = make([]byte, allocLen)
	}
	s.touchLocked(p)
	n := copy(p.data[off:], b)
	return n, nil
}

func (p *ramPiece) MarkComplete() error {
	s := p.torrent.store
	s.mu.Lock()
	defer s.mu.Unlock()
	if p.data != nil {
		p.complete = true
		s.touchLocked(p)
	}
	return nil
}

func (p *ramPiece) MarkNotComplete() error {
	s := p.torrent.store
	s.mu.Lock()
	defer s.mu.Unlock()
	p.complete = false
	return nil
}

func (p *ramPiece) Completion() storage.Completion {
	s := p.torrent.store
	s.mu.Lock()
	defer s.mu.Unlock()
	return storage.Completion{
		Complete: p.complete && p.data != nil,
		Ok:       true,
	}
}
