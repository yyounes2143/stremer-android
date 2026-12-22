package webtorengine

import (
	"container/list"
	"context"
	"io"
	"sync"
	"sync/atomic"
	"time"

	"github.com/anacrolix/torrent/metainfo"
	"github.com/anacrolix/torrent/storage"
)

const ramReadHotWindowNanos = int64(5 * time.Second)

// ramStorage implements anacrolix/torrent storage.ClientImpl using a bounded 100% RAM LRU ring cache.
//
// Zero flash/disk wear on Android, instant eviction of played pieces behind the playhead,
// active-reader protection, and explicit pinning for Head + Tail metadata pieces (MKV Cues / MP4 moov)
// so seeks never re-download container index metadata.
type ramStorage struct {
	mu        sync.RWMutex
	allocCond *sync.Cond
	maxBytes  int64
	curBytes  int64
	lru       *list.List // front = most recently used, back = least recently used
	torrents  map[metainfo.Hash]*ramTorrent
	onEvict   func(ih metainfo.Hash, pieceIdx int)
}

func newRAMStorage(maxBytes int64) *ramStorage {
	if maxBytes < 16*1024*1024 {
		maxBytes = 64 * 1024 * 1024
	}
	s := &ramStorage{
		maxBytes: maxBytes,
		lru:      list.New(),
		torrents: make(map[metainfo.Hash]*ramTorrent),
	}
	s.allocCond = sync.NewCond(&s.mu)
	return s
}

func (s *ramStorage) SetOnEvict(fn func(ih metainfo.Hash, pieceIdx int)) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.onEvict = fn
}

func (s *ramStorage) UpdatePlayhead(ih metainfo.Hash, pieceIdx int) {
	if pieceIdx < 0 {
		return
	}
	s.mu.Lock()
	if rt, ok := s.torrents[ih]; ok {
		rt.playheadPiece = pieceIdx
	}
	s.mu.Unlock()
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
	if len(indices) == 0 {
		return
	}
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

func (s *ramStorage) PinReader(ih metainfo.Hash, startPiece, endPiece int) {
	s.adjustReaderRefs(ih, startPiece, endPiece, 1)
}

func (s *ramStorage) UnpinReader(ih metainfo.Hash, startPiece, endPiece int) {
	s.adjustReaderRefs(ih, startPiece, endPiece, -1)
}

func (s *ramStorage) adjustReaderRefs(ih metainfo.Hash, startPiece, endPiece, delta int) {
	if delta == 0 || endPiece < startPiece {
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	rt, ok := s.torrents[ih]
	if !ok || len(rt.pieces) == 0 {
		return
	}
	if startPiece < 0 {
		startPiece = 0
	}
	if endPiece >= len(rt.pieces) {
		endPiece = len(rt.pieces) - 1
	}
	for i := startPiece; i <= endPiece; i++ {
		p := rt.pieces[i]
		p.activeReaders += delta
		if p.activeReaders < 0 {
			p.activeReaders = 0
		}
	}
}

// IsPinnedOrActive reports whether pieceIdx is explicitly pinned or held by an active HTTP reader.
func (s *ramStorage) IsPinnedOrActive(ih metainfo.Hash, pieceIdx int) bool {
	s.mu.RLock()
	defer s.mu.RUnlock()
	rt, ok := s.torrents[ih]
	if !ok || pieceIdx < 0 || pieceIdx >= len(rt.pieces) {
		return false
	}
	p := rt.pieces[pieceIdx]
	return p.pinned || p.activeReaders > 0
}

// BytesStored returns the total resident bytes stored in RAM across indices (for preload telemetry).
func (s *ramStorage) BytesStored(ih metainfo.Hash, indices []int) int64 {
	if len(indices) == 0 {
		return 0
	}
	s.mu.RLock()
	defer s.mu.RUnlock()
	rt, ok := s.torrents[ih]
	if !ok {
		return 0
	}
	var total int64
	for _, idx := range indices {
		if idx < 0 || idx >= len(rt.pieces) {
			continue
		}
		p := rt.pieces[idx]
		if p.data == nil {
			continue
		}
		if p.complete {
			total += p.length
		} else if p.bytesWritten > 0 {
			if p.bytesWritten > p.length {
				total += p.length
			} else {
				total += p.bytesWritten
			}
		}
	}
	return total
}

func (s *ramStorage) OpenTorrent(_ context.Context, info *metainfo.Info, infoHash metainfo.Hash) (storage.TorrentImpl, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	if existing, ok := s.torrents[infoHash]; ok && !existing.closed && len(existing.pieces) == info.NumPieces() {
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
	s.allocCond.Broadcast()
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
	nowNano := time.Now().UnixNano()
	var evicted []evictedPieceRef

	canEvict := func(p *ramPiece, allowPinned, allowPlayhead, allowHotRead, allowActive bool) bool {
		if p == protect || p.allocating {
			return false
		}
		if !allowActive && p.activeReaders > 0 {
			return false
		}
		if !allowPinned && p.pinned {
			return false
		}
		if !allowHotRead {
			if lr := p.lastReadAt.Load(); lr > 0 && nowNano-lr < ramReadHotWindowNanos {
				return false
			}
		}
		if !allowPlayhead {
			ph := p.torrent.playheadPiece
			if ph > 0 && p.index >= ph-2 && p.index <= ph+2 {
				return false
			}
		}
		return true
	}

	evictPass := func(match func(p *ramPiece) bool) {
		for e := s.lru.Back(); e != nil && s.curBytes > s.maxBytes; {
			prev := e.Prev()
			p := e.Value.(*ramPiece)
			if match(p) {
				if s.evictPieceLocked(p) {
					evicted = append(evicted, evictedPieceRef{ih: p.torrent.ih, index: p.index})
				}
			}
			e = prev
		}
	}

	// Pass 1: unpinned, idle, not hot-read pieces strictly BEHIND the active playhead.
	evictPass(func(p *ramPiece) bool {
		ph := p.torrent.playheadPiece
		return canEvict(p, false, false, false, false) && ph > 0 && p.index < ph-2
	})
	// Pass 2: any other unpinned, idle, not hot-read piece outside immediate playhead [ph-2..ph+2].
	evictPass(func(p *ramPiece) bool {
		return canEvict(p, false, false, false, false)
	})
	// Pass 3: any remaining unpinned, idle piece (even if hot-read or near playhead).
	evictPass(func(p *ramPiece) bool {
		return canEvict(p, false, true, true, false)
	})
	// Pass 4 (last-resort OOM guard): evict pinned idle pieces ONLY if zero unpinned/idle budget remains.
	// Pieces held by activeReaders > 0 or currently being written (protect) are always preserved.
	evictPass(func(p *ramPiece) bool {
		return canEvict(p, true, true, true, false)
	})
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
	if p.allocating && p.allocReserved > 0 {
		s.curBytes -= p.allocReserved
		if s.curBytes < 0 {
			s.curBytes = 0
		}
		p.allocReserved = 0
		p.allocating = false
	}
	p.complete = false
	p.bytesWritten = 0
	p.lastReadAt.Store(0)
	return wasComplete
}

func (s *ramStorage) touchLocked(p *ramPiece) {
	if p.lruElem != nil {
		if p.lruElem != s.lru.Front() {
			s.lru.MoveToFront(p.lruElem)
		}
	} else {
		p.lruElem = s.lru.PushFront(p)
	}
}

type ramTorrent struct {
	store         *ramStorage
	ih            metainfo.Hash
	pieces        []*ramPiece
	playheadPiece int
	closed        bool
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
			rt.store.allocCond.Broadcast()
			return nil
		},
	}
}

func (rt *ramTorrent) clearAllLocked() {
	rt.closed = true
	for _, p := range rt.pieces {
		rt.store.evictPieceLocked(p)
	}
}

type ramPiece struct {
	torrent       *ramTorrent
	index         int
	length        int64
	data          []byte
	bytesWritten  int64
	complete      bool
	pinned        bool
	activeReaders int
	allocating    bool
	allocReserved int64
	lastReadAt    atomic.Int64
	lruElem       *list.Element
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
	if n > 0 {
		p.lastReadAt.Store(time.Now().UnixNano())
	}
	s.mu.RUnlock()
	if n < len(b) {
		return n, io.EOF
	}
	return n, nil
}

func (p *ramPiece) WriteAt(b []byte, off int64) (int, error) {
	s := p.torrent.store
	if off < 0 {
		return 0, io.ErrShortWrite
	}

	s.mu.Lock()
	for p.data == nil && p.allocating && !p.torrent.closed {
		s.allocCond.Wait()
	}
	if p.torrent.closed {
		s.mu.Unlock()
		return 0, io.ErrClosedPipe
	}

	if p.data == nil {
		allocLen := p.length
		if need := off + int64(len(b)); need > allocLen {
			allocLen = need
		}
		if allocLen <= 0 {
			s.mu.Unlock()
			return 0, nil
		}
		// Reserve budget and evict under lock, then allocate/zero the slice OUTSIDE s.mu!
		s.curBytes += allocLen
		evicted := s.evictLocked(p)
		cb := s.onEvict
		p.allocating = true
		p.allocReserved = allocLen
		s.mu.Unlock()

		// Notify anacrolix synchronously right after releasing s.mu (no goroutine race window).
		s.notifyEvicted(cb, evicted)

		buf := make([]byte, allocLen)

		s.mu.Lock()
		if p.torrent.closed || !p.allocating {
			// Piece/torrent was closed while we allocated outside the lock.
			s.mu.Unlock()
			return 0, io.ErrClosedPipe
		}
		p.data = buf
		p.allocating = false
		p.allocReserved = 0
		s.allocCond.Broadcast()
	}

	if off >= int64(len(p.data)) {
		s.mu.Unlock()
		return 0, io.ErrShortWrite
	}
	s.touchLocked(p)
	n := copy(p.data[off:], b)
	if n > 0 {
		p.bytesWritten += int64(n)
		if p.bytesWritten > p.length && p.length > 0 {
			p.bytesWritten = p.length
		}
	}
	s.mu.Unlock()
	return n, nil
}

func (p *ramPiece) MarkComplete() error {
	s := p.torrent.store
	s.mu.Lock()
	defer s.mu.Unlock()
	if p.data != nil {
		p.complete = true
		if p.length > 0 {
			p.bytesWritten = p.length
		}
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
