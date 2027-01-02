package multipath

import (
	"context"
	"errors"
	"fmt"
	"sync"
	"sync/atomic"
	"time"
)

const pendingLimit = 256

var queueFull = errors.New("multipath pending request limit reached")

// Signals belongs to one VPN session. Android can call Notify/Stop/Snapshot
// while holding its manager lock: none acquire group.mu or call the platform.
type Signals struct {
	limiter                         limiter
	smart                           atomic.Uint32
	retiring, cancelled             atomic.Int64
	association                     atomic.Uint64
	config                          atomic.Pointer[settingsBalance]
	view                            atomic.Pointer[balanceView]
	wake                            [2]chan struct{}
	stopped                         chan struct{}
	once                            sync.Once
	start                           time.Time
	startup, recovery               time.Duration
	pending, resumed, exceeded      atomic.Int64
	startupWaits                    atomic.Int64
	startupExpired, recoveryExpired atomic.Int64
}

func NewSignals(startup, recovery time.Duration) *Signals {
	return &Signals{wake: [2]chan struct{}{make(chan struct{}, 1), make(chan struct{}, 1)}, stopped: make(chan struct{}), start: time.Now(), startup: startup, recovery: recovery}
}
func (s *Signals) Notify() {
	for _, ch := range s.wake {
		select {
		case ch <- struct{}{}:
		default:
		}
	}
}
func (s *Signals) Stop() { s.once.Do(func() { close(s.stopped) }) }
func (s *Signals) Snapshot() string {
	return fmt.Sprintf("%d,%d,%d,%d,%d,%d", s.pending.Load(), s.resumed.Load(), s.startupExpired.Load(), s.recoveryExpired.Load(), s.exceeded.Load(), s.startupWaits.Load())
}

type bootstrapKey struct{}

// One shared deadline and broadcast per outage. All fields under group.mu.
type window struct {
	until   time.Time
	changed chan struct{}
	timer   *time.Timer
}

func (g *group) finishLocked() {
	if w := g.window; w != nil {
		if w.timer != nil {
			w.timer.Stop()
		}
		if w.changed != nil {
			close(w.changed)
		}
		g.window = nil
	}
}
func (g *group) expireLocked(w *window) {
	if g.window != w || w.timer == nil {
		return
	}
	w.timer = nil
	if g.started {
		g.signals.recoveryExpired.Add(1)
	} else {
		g.signals.startupExpired.Add(1)
	}
	if w.changed != nil {
		close(w.changed)
	}
	w.changed = nil
}
func (g *group) updateLocked(online bool) {
	s := g.signals
	if s == nil {
		return
	}
	if online {
		if w := g.window; w != nil && !time.Now().Before(w.until) {
			g.expireLocked(w)
		}
		g.finishLocked()
		g.started = true
		return
	}
	if g.window != nil {
		return
	}
	duration, base := s.startup, s.start
	if g.started {
		duration, base = s.recovery, time.Now()
	}
	w := &window{until: base.Add(duration)}
	g.window = w
	if duration <= 0 {
		return
	}
	w.changed = make(chan struct{})
	w.timer = time.AfterFunc(time.Until(w.until), func() {
		g.mu.Lock()
		defer g.mu.Unlock()
		g.expireLocked(w)
	})
}
func (g *group) syncReadyLocked() {
	if g.signals == nil {
		return
	}
	for _, l := range g.ready {
		if g.usable(l) {
			g.updateLocked(true)
			return
		}
	}
	g.updateLocked(false)
}
func (g *group) usable(l *link) bool {
	return l != nil && !l.failed.Load() && l.ctx.Err() == nil && g.platform.Generation(l.id) == l.generation
}

func (g *group) await(ctx context.Context) (*link, error) { return g.waitSelect(ctx, false) }
func (g *group) waitSelect(ctx context.Context, reserve bool) (*link, error) {
	if ctx.Value(bootstrapKey{}) != nil {
		return nil, unavailable
	}
	s := g.signals
	if s == nil {
		return g.selectLink(reserve)
	}
	g.mu.Lock()
	if ctx.Err() != nil {
		g.mu.Unlock()
		return nil, ctx.Err()
	}
	select {
	case <-s.stopped:
		g.mu.Unlock()
		return nil, context.Canceled
	default:
	}
	if l, e := g.pickLocked(reserve); e == nil {
		g.updateLocked(true)
		g.mu.Unlock()
		return l, nil
	}
	g.updateLocked(false)
	w := g.window
	if w.changed == nil || !time.Now().Before(w.until) {
		g.mu.Unlock()
		return nil, unavailable
	}
	if s.pending.Load() >= pendingLimit {
		s.exceeded.Add(1)
		g.mu.Unlock()
		return nil, queueFull
	}
	s.pending.Add(1)
	if !g.started {
		s.startupWaits.Add(1)
	}
	changed := w.changed
	g.mu.Unlock()
	defer s.pending.Add(-1)
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	case <-s.stopped:
		return nil, context.Canceled
	case <-changed:
	}
	g.mu.Lock()
	defer g.mu.Unlock()
	if ctx.Err() != nil {
		return nil, ctx.Err()
	}
	select {
	case <-s.stopped:
		return nil, context.Canceled
	default:
	}
	if w.changed == nil {
		return nil, unavailable
	}
	l, err := g.pickLocked(reserve)
	if err == nil {
		s.resumed.Add(1)
	}
	return l, err
}
