package webtorengine

import (
	"sync"
	"time"

	"github.com/anacrolix/torrent"
	"github.com/anacrolix/torrent/metainfo"
)

// lingerEntry mirrors webtor-io/torrent-web-seeder's linger.go grace-period mechanism:
// When MPV or ExoPlayer closes an HTTP Range socket briefly (during reconnects or micro-probes),
// anacrolix/torrent normally drops piece priorities to None immediately, wasting in-flight blocks.
// lingerManager holds unpinned/inactive pieces at PiecePriorityNormal for a short grace period (20s),
// and cancels them immediately if a distant Seek arrives or the torrent is dropped.
type lingerEntry struct {
	ih         metainfo.Hash
	t          *torrent.Torrent
	startPiece int
	endPiece   int
	timer      *time.Timer
}

type lingerManager struct {
	mu       sync.Mutex
	entries  map[metainfo.Hash]*lingerEntry
	grace    time.Duration
	canClear func(ih metainfo.Hash, pieceIdx int) bool
}

func newLingerManager(grace time.Duration) *lingerManager {
	if grace <= 0 {
		grace = 20 * time.Second
	}
	return &lingerManager{
		entries: make(map[metainfo.Hash]*lingerEntry),
		grace:   grace,
	}
}

// SetCanClear installs a guard predicate deciding whether a piece may be downgraded or cleared.
// Return false for pinned metadata pieces or pieces held by an active reader.
func (lm *lingerManager) SetCanClear(fn func(ih metainfo.Hash, pieceIdx int) bool) {
	lm.mu.Lock()
	defer lm.mu.Unlock()
	lm.canClear = fn
}

// HoldWindow keeps eligible pieces [startPiece..endPiece] at PiecePriorityNormal for the grace period.
// Pinned or actively-read pieces are never downgraded.
func (lm *lingerManager) HoldWindow(t *torrent.Torrent, startPiece, endPiece int) {
	if t == nil || t.Info() == nil {
		return
	}
	numPieces := t.NumPieces()
	if numPieces <= 0 {
		return
	}
	if startPiece < 0 {
		startPiece = 0
	}
	if endPiece >= numPieces {
		endPiece = numPieces - 1
	}
	if endPiece < startPiece {
		return
	}

	ih := t.InfoHash()

	lm.mu.Lock()
	defer lm.mu.Unlock()

	if prev, ok := lm.entries[ih]; ok {
		lm.releaseEntryLocked(prev)
		delete(lm.entries, ih)
	}

	for i := startPiece; i <= endPiece; i++ {
		if lm.canClear != nil && !lm.canClear(ih, i) {
			continue
		}
		p := t.Piece(i)
		if !p.State().Complete {
			p.SetPriority(torrent.PiecePriorityNormal)
		}
	}

	entry := &lingerEntry{
		ih:         ih,
		t:          t,
		startPiece: startPiece,
		endPiece:   endPiece,
	}
	entry.timer = time.AfterFunc(lm.grace, func() {
		lm.mu.Lock()
		defer lm.mu.Unlock()
		cur, ok := lm.entries[ih]
		if ok && cur == entry {
			lm.releaseEntryLocked(cur)
			delete(lm.entries, ih)
		}
	})
	lm.entries[ih] = entry
}

// CancelIfDistant clears any lingering window if the new seek jumped outside the grace neighborhood.
func (lm *lingerManager) CancelIfDistant(ih metainfo.Hash, newPiece int, radius int) {
	lm.mu.Lock()
	defer lm.mu.Unlock()
	entry, ok := lm.entries[ih]
	if !ok {
		return
	}
	if newPiece < entry.startPiece-radius || newPiece > entry.endPiece+radius {
		lm.releaseEntryLocked(entry)
		delete(lm.entries, ih)
	}
}

func (lm *lingerManager) Cancel(ih metainfo.Hash) {
	lm.mu.Lock()
	defer lm.mu.Unlock()
	if entry, ok := lm.entries[ih]; ok {
		lm.releaseEntryLocked(entry)
		delete(lm.entries, ih)
	}
}

func (lm *lingerManager) CancelAll() {
	lm.mu.Lock()
	defer lm.mu.Unlock()
	for ih, entry := range lm.entries {
		lm.releaseEntryLocked(entry)
		delete(lm.entries, ih)
	}
}

func (lm *lingerManager) releaseEntryLocked(entry *lingerEntry) {
	if entry.timer != nil {
		entry.timer.Stop()
	}
	if entry.t != nil && entry.t.Info() != nil {
		numPieces := entry.t.NumPieces()
		for i := entry.startPiece; i <= entry.endPiece && i < numPieces; i++ {
			if i >= 0 {
				if lm.canClear != nil && !lm.canClear(entry.ih, i) {
					continue
				}
				entry.t.Piece(i).SetPriority(torrent.PiecePriorityNone)
			}
		}
	}
}
