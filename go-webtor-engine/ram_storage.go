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
	mu       sync.RWMutex
	maxBytes int64
	curBytes int64
	lru      *list.List // front = most recently used, back = least recently used
	torrents map[metainfo.Hash]*ramTorrent
	onEvict  func(ih metainfo.Hash, pieceIdx int)
}

func newRAMStorage(maxBytes int64) *ramStorage {
	if maxBytes < 16*1024*1024 {
		maxBytes = 128 * 1024 * 1024
	}
	return &ramStorage{
		maxBytes: maxBytes,
		lru:      list.New(),
		torrents: make(map[metainfo.Hash]*ramTorrent),
	}
}

func (s *ramStorage) SetOnEvict(fn func(ih metainfo.Hash, pieceIdx int)) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.onEvict = fn
}

func (s *ramStorage) UpdatePlayhead(ih metainfo.Hash, pieceIdx int) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if rt, ok := s.torrents[ih]; ok {
		rt.playheadPiece = pieceIdx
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
	s.maxBytes = maxBytes
	evicted := s.evictLocked(nil)
	cb := s.onEvict
	s.mu.Unlock()
	s.notifyEvicted(cb, evicted)
}

func (s *ramStorage) Capacity() int64 {
	s.mu.RLock()
	defer s.mu.RUnlock()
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

type evictedPieceRef struct {
	ih    metainfo.Hash
	index int
}

func (s *ramStorage) notifyEvicted(cb func(metainfo.Hash, int), evicted []evictedPieceRef) {
	if cb == nil || len(evicted) == 0 {
		return
	}
	for _, ref := range evicted {
		cb(ref.ih, ref.index)
	}
}

func (s *ramStorage) evictLocked(protect *ramPiece) []evictedPieceRef {
	if s.curBytes <= s.maxBytes {
		return nil
	}
	var evicted []evictedPieceRef
	// Pass 1: evict unpinned pieces strictly BEHIND the active playhead first so we never
	// discard future readahead pieces!
	for e := s.lru.Back(); e != nil && s.curBytes > s.maxBytes; {
		prev := e.Prev()
		p := e.Value.(*ramPiece)
		ph := p.torrent.playheadPiece
		if p != protect && !p.pinned && ph > 0 && p.index < ph-2 {
			if s.evictPieceLocked(p) {
				evicted = append(evicted, evictedPieceRef{ih: p.torrent.ih, index: p.index})
			}
		}
		e = prev
	}
	// Pass 2: evict any other unpinned oldest pieces
	for e := s.lru.Back(); e != nil && s.curBytes > s.maxBytes; {
		prev := e.Prev()
		p := e.Value.(*ramPiece)
		if p != protect && !p.pinned {
			if s.evictPieceLocked(p) {
				evicted = append(evicted, evictedPieceRef{ih: p.torrent.ih, index: p.index})
			}
		}
		e = prev
	}
	// Pass 3 (emergency OOM guard): if still over budget, evict any oldest piece except current
	for e := s.lru.Back(); e != nil && s.curBytes > s.maxBytes; {
		prev := e.Prev()
		p := e.Value.(*ramPiece)
		if p != protect {
			if s.evictPieceLocked(p) {
				evicted = append(evicted, evictedPieceRef{ih: p.torrent.ih, index: p.index})
			}
		}
		e = prev
	}
	return evicted
}

func (s *ramStorage) evictPieceLocked(p *ramPiece) bool {
	wasComplete := p.complete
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
	return wasComplete
}

func (s *ramStorage) touchLocked(p *ramPiece) {
	if p.lruElem != nil {
		s.lru.MoveToFront(p.lruElem)
	} else {
		p.lruElem = s.lru.PushFront(p)
	}
}

type ramTorrent struct {
	store         *ramStorage
	ih            metainfo.Hash
	pieces        []*ramPiece
	playheadPiece int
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
	s.mu.RLock()
	data := p.data
	if data == nil || off < 0 || off >= int64(len(data)) {
		s.mu.RUnlock()
		return 0, io.EOF
	}
	n := copy(b, data[off:])
	s.mu.RUnlock()
	if n < len(b) {
		return n, io.EOF
	}
	return n, nil
}

func (p *ramPiece) WriteAt(b []byte, off int64) (int, error) {
	s := p.torrent.store
	s.mu.Lock()

	if off < 0 {
		s.mu.Unlock()
		return 0, io.ErrShortWrite
	}
	var evicted []evictedPieceRef
	var cb func(metainfo.Hash, int)
	if p.data == nil {
		allocLen := p.length
		if need := off + int64(len(b)); need > allocLen {
			allocLen = need
		}
		if allocLen <= 0 {
			s.mu.Unlock()
			return 0, nil
		}
		// Evict before allocating so RAM stays tightly bounded on low-memory phones
		s.curBytes += allocLen
		evicted = s.evictLocked(p)
		cb = s.onEvict
		p.data = make([]byte, allocLen)
	}
	s.touchLocked(p)
	n := copy(p.data[off:], b)
	s.mu.Unlock()
	if len(evicted) > 0 && cb != nil {
		go s.notifyEvicted(cb, evicted)
	}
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
	s.mu.RLock()
	defer s.mu.RUnlock()
	return storage.Completion{
		Complete: p.complete && p.data != nil,
		Ok:       true,
	}
}
