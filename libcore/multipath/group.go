// Package multipath schedules logical sessions, never individual packets.
package multipath

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"sync"
	"sync/atomic"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/service"
)

type Platform interface {
	ProbeHosts() string
	Preferred() int32
	WifiRoute(generation int64) string
	Generation(channel int32) int64
	BindTransport(fd, channel int32, generation int64) error
	ResolveEndpoint(host string, channel int32, generation int64) (string, error)
	Report(channel int32, generation int64, state string, active, up, down int64)
}

var unavailable = errors.New("no validated VPN channel")

type counters struct {
	lifetime
	active, up, down atomic.Int64
}
type link struct {
	signals    *Signals
	platform   Platform
	opening    int64 // group.mu
	ctx        context.Context
	cancel     context.CancelFunc
	id         int32
	generation int64
	stats      *counters
	proxy      adapter.Outbound
	failed     atomic.Bool
	recheck    chan struct{}
	mu         sync.Mutex
	live       map[*lease]struct{}
}

func newLink(ctx context.Context, id int32, gen int64, c *counters) *link {
	ctx, cancel := context.WithCancel(ctx)
	return &link{ctx: ctx, cancel: cancel, id: id, generation: gen, stats: c, recheck: make(chan struct{}, 1), live: make(map[*lease]struct{})}
}
func (l *link) failEndpoint() {
	if !l.failed.Swap(true) {
		select {
		case l.recheck <- struct{}{}:
		default:
		}
	}
}
func (l *link) stop() {
	l.cancel()
	l.mu.Lock()
	live := l.live
	l.live = nil
	l.mu.Unlock()
	// Break physical I/O first, including a multiplexed stream waiting on a write.
	for _, logical := range []bool{false, true} {
		for c := range live {
			if c.logical == logical {
				c.Close()
			}
		}
	}
}

type lease struct {
	pace       *paceState
	paceClosed bool
	writeOrder chan struct{}
	activity
	l       *link
	socket  io.Closer
	logical bool
	once    sync.Once
	err     error
}

func (l *link) track(socket io.Closer, logical bool) (*lease, error) {
	l.mu.Lock()
	if l.live == nil || l.ctx.Err() != nil {
		l.mu.Unlock()
		socket.Close()
		return nil, unavailable
	}
	c := &lease{l: l, socket: socket, logical: logical}
	l.live[c] = struct{}{}
	l.stats.leases.Add(1)
	c.last = time.Now()
	if logical {
		c.writeOrder = make(chan struct{}, 1)
		l.stats.active.Add(1)
	}
	l.mu.Unlock()
	return c, nil
}
func (c *lease) Close() error {
	c.once.Do(func() {
		c.interrupt(-2, time.Time{})
		c.l.mu.Lock()
		// stop detaches the map under the same lock before iterating it.
		delete(c.l.live, c)
		c.l.mu.Unlock()
		if c.logical {
			c.l.stats.active.Add(-1)
		}
		c.l.stats.closing.Add(1)
		c.err = c.socket.Close()
		c.l.stats.closing.Add(-1)
		c.l.stats.closed.Add(1)
		c.l.stats.leases.Add(-1)
	})
	return c.err
}

type stream struct {
	net.Conn
	owner *lease
}

func (c *stream) Upstream() any { return c.Conn }
func (c *stream) Close() error  { return c.owner.Close() }

// Once the underlying socket has returned data, the caller owns it even
// if the pacing wait fails. Preserve the original error and UDP address.
func (o *lease) received(n int, err error) error {
	if n > 0 && o.logical {
		o.l.stats.down.Add(int64(n))
		o.bytes.Add(int64(n))
		if o.limited(0) {
			if paceErr := o.paceBytes(0, n); err == nil {
				return paceErr
			}
		}
	}
	return err
}
func (c *stream) Read(p []byte) (int, error) {
	n, e := c.Conn.Read(p)
	return n, c.owner.received(n, e)
}
func (c *stream) Write(p []byte) (int, error) {
	// Serialize whole application writes before observing the current mode.
	// The physical transport never splits writes or uses the limiter.
	if !c.owner.logical {
		return c.write(p)
	}
	c.owner.writeOrder <- struct{}{}
	defer func() { <-c.owner.writeOrder }()
	if !c.owner.limited(1) {
		return c.write(p)
	}
	total := 0
	for len(p) > 0 {
		size := len(p)
		if !c.owner.udp.Load() {
			size = min(max(256, int(c.owner.l.signals.limiter.chunk[c.owner.l.id].Load())), size)
		}
		if e := c.owner.paceBytes(1, size); e != nil {
			return total, e
		}
		n, e := c.write(p[:size])
		total += n
		if e != nil {
			return total, e
		}
		if n != size {
			return total, io.ErrShortWrite
		}
		p = p[n:]
	}
	return total, nil
}
func (c *stream) write(p []byte) (int, error) {
	if c.owner.logical {
		c.owner.writers.Add(1)
	}
	n, e := c.Conn.Write(p)
	if c.owner.logical {
		c.owner.writers.Add(-1)
		c.owner.l.stats.up.Add(int64(n))
		c.owner.bytes.Add(int64(n))
	}
	return n, e
}

type packets struct {
	net.PacketConn
	owner *lease
}

func (c *packets) Upstream() any { return c.PacketConn }
func (c *packets) Close() error  { return c.owner.Close() }
func (c *packets) ReadFrom(p []byte) (int, net.Addr, error) {
	n, a, e := c.PacketConn.ReadFrom(p)
	return n, a, c.owner.received(n, e)
}
func (c *packets) WriteTo(p []byte, a net.Addr) (int, error) {
	if c.owner.limited(1) {
		if e := c.owner.paceBytes(1, len(p)); e != nil {
			return 0, e
		}
	}
	c.owner.writers.Add(1)
	n, e := c.PacketConn.WriteTo(p, a)
	c.owner.writers.Add(-1)
	c.owner.l.stats.up.Add(int64(n))
	c.owner.bytes.Add(int64(n))
	return n, e
}

type group struct {
	balance scheduler
	windows [2]rateWindow
	outbound.Adapter
	ctx      context.Context
	platform Platform
	build    func(*link, *adapter.Scope) (adapter.Outbound, error)
	mu       sync.Mutex
	next     int
	ready    [2]*link
	stats    [2]counters
	signals  *Signals
	window   *window
	started  bool
}

func (g *group) pick() (*link, error) { return g.selectLink(false) }
func (g *group) selectLink(reserve bool) (*link, error) {
	g.mu.Lock()
	defer g.mu.Unlock()
	return g.pickLocked(reserve)
}
func (g *group) pickLocked(reserve bool) (*link, error) {
	if g.signals != nil {
		select {
		case <-g.signals.stopped:
			return nil, context.Canceled
		default:
		}
	}
	g.syncBalanceLocked()
	start := g.next
	pref := g.platform.Preferred()
	if pref == 0 || pref == 1 {
		start = int(pref)
	} else if g.balance.cfg.Strategy != roundRobin {
		a, c := g.usable(g.ready[0]), g.usable(g.ready[1])
		if !a && !c {
			return nil, unavailable
		}
		if !a {
			start = 1
		} else if !c {
			start = 0
		} else {
			start = g.balance.choose(start, g.loads())
		}
	}
	for offset := 0; offset < 2; offset++ {
		i := (start + offset) % 2
		l := g.ready[i]
		if g.usable(l) {
			g.next = 1 - i
			if reserve {
				l.opening++
			}
			return l, nil
		}
	}
	return nil, unavailable
}

// Retry only during setup, before the caller can send any payload.
func openSession[T io.Closer](g *group, ctx context.Context, dial func(context.Context, adapter.Outbound) (T, error)) (T, *lease, error) {
	var zero T
	var previous *link
	defer func() {
		if g.signals != nil && ctx.Err() != nil {
			g.signals.cancelled.Add(1)
		}
	}()
	for range 2 {
		var l *link
		var err error
		if previous == nil {
			l, err = g.waitSelect(ctx, true)
		} else {
			l, err = g.selectLink(true)
		}
		if err != nil {
			return zero, nil, err
		}
		if l == previous || ctx.Err() != nil || !g.usable(l) {
			g.mu.Lock()
			l.opening--
			g.mu.Unlock()
			if ctx.Err() != nil {
				return zero, nil, ctx.Err()
			}
			if previous == nil {
				previous = l
				continue
			}
			return zero, nil, unavailable
		}
		attempt, cancel := context.WithCancel(ctx)
		stop := context.AfterFunc(l.ctx, cancel)
		c, err := dial(attempt, l.proxy)
		stop()
		cancel()
		var owner *lease
		if err == nil {
			owner, err = l.track(c, true)
		}
		g.mu.Lock()
		l.opening--
		stale := g.ready[l.id] != l || l.failed.Load() || l.ctx.Err() != nil || g.platform.Generation(l.id) != l.generation
		if !stale && ctx.Err() == nil && err == nil {
			w := &g.windows[l.id]
			w.counts[w.index%60]++
		}
		g.mu.Unlock()
		if !stale && ctx.Err() == nil {
			return c, owner, err
		}
		if owner != nil {
			owner.Close()
		}
		if ctx.Err() != nil {
			return zero, nil, ctx.Err()
		}
		previous = l
	}
	return zero, nil, unavailable
}

func (g *group) DialContext(ctx context.Context, network string, d M.Socksaddr) (net.Conn, error) {
	c, o, e := openSession(g, ctx, func(ctx context.Context, p adapter.Outbound) (net.Conn, error) { return p.DialContext(ctx, network, d) })
	if e != nil {
		return nil, e
	}
	o.udp.Store(network == "udp" || network == "udp4" || network == "udp6")
	return &stream{c, o}, nil
}
func (g *group) ListenPacket(ctx context.Context, d M.Socksaddr) (net.PacketConn, error) {
	c, o, e := openSession(g, ctx, func(ctx context.Context, p adapter.Outbound) (net.PacketConn, error) { return p.ListenPacket(ctx, d) })
	if e != nil {
		return nil, e
	}
	o.udp.Store(true)
	return &packets{c, o}, nil
}
func (g *group) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if stage != adapter.StartStateStarted {
		return nil
	}
	ctx, cancel := context.WithCancel(g.ctx)
	g.mu.Lock()
	if g.signals == nil {
		g.signals = NewSignals(0, 0)
	}
	g.updateLocked(false)
	g.mu.Unlock()
	var wg sync.WaitGroup
	for i := range 2 {
		wg.Go(func() { g.watch(ctx, int32(i)) })
	}
	scope.Add(func() error {
		g.signals.Stop()
		cancel()
		wg.Wait()
		g.mu.Lock()
		g.finishLocked()
		g.mu.Unlock()
		return nil
	})
	return nil
}
func (g *group) watch(ctx context.Context, id int32) {
	tick := time.NewTicker(time.Second)
	defer tick.Stop()
	var current *link
	var done chan struct{}
	retire := func() {
		if current == nil {
			return
		}
		g.mu.Lock()
		current.cancel()
		g.ready[id] = nil
		g.balance.update(time.Now(), [2]bool{g.ready[0] != nil, g.ready[1] != nil}, g.loads())
		g.balance.reset(id, 0)
		g.syncReadyLocked()
		g.mu.Unlock()
		g.signals.retiring.Add(1)
		current.stop()
		<-done
		g.signals.retiring.Add(-1)
		current = nil
		if router := service.FromContext[adapter.DNSRouter](ctx); router != nil {
			router.ClearCache()
		}
	}
	defer retire()
	for {
		gen := g.platform.Generation(id)
		if current != nil && current.generation != gen {
			retire()
		}
		// Keep sampling during slow probes, independently of probe completion.
		if current != nil {
			s := current.stats
			g.platform.Report(id, gen, "stats", s.active.Load(), s.up.Load(), s.down.Load())
		}
		if gen > 0 && current == nil {
			g.mu.Lock()
			g.balance.reset(id, gen)
			w := &g.windows[id]
			w.down = g.stats[id].down.Load()
			w.up = g.stats[id].up.Load()
			w.last = time.Now()
			g.mu.Unlock()
			current = newLink(context.WithValue(ctx, bootstrapKey{}, true), id, gen, &g.stats[id])
			current.signals, current.platform = g.signals, g.platform
			done = make(chan struct{})
			go g.run(current, done)
		}
		if id == 0 {
			g.refreshBalance(time.Now())
		}
		select {
		case <-ctx.Done():
			return
		case <-tick.C:
		case <-g.signals.wake[id]:
		case <-g.signals.stopped:
			return
		}
	}
}
func (g *group) run(l *link, done chan struct{}) {
	defer close(done)
	report := func(state string) {
		s := l.stats
		g.platform.Report(l.id, l.generation, state, s.active.Load(), s.up.Load(), s.down.Load())
	}
	if g.build == nil {
		report("unsupported")
		return
	}
	scope := adapter.NewScope(l.ctx, nil)
	defer scope.Close()
	report("checking")
	proxy, err := g.build(l, scope)
	if err != nil {
		report("unsupported")
		return
	}
	l.proxy = proxy
	tick := time.NewTicker(time.Second)
	defer tick.Stop()
	hosts := probeHosts(g.platform.ProbeHosts())
	failures := 0
	var next, measured time.Time
	state := "checking"
	for l.ctx.Err() == nil {
		if time.Now().After(next) || (g.isReady(l) && l.failed.Load()) {
			g.mu.Lock()
			withdrawn := l.failed.Swap(false)
			if withdrawn {
				g.ready[l.id] = nil
				state = "checking"
				g.syncReadyLocked()
			}
			g.mu.Unlock()
			if withdrawn {
				report("withdrawn")
			} else {
				report("checking")
			}
			epoch := g.signals.association.Load()
			var target string
			var ms float64
			reason := checkHosts(l.ctx, hosts, func(ctx context.Context, host string) string {
				target = host
				return probe(ctx, l, host, &ms)
			}, func(reason string) { report("fallback:" + reason) })
			if l.failed.Load() && reason == "" {
				reason = "server"
			}
			if g.platform.Generation(l.id) != l.generation {
				return
			}
			g.mu.Lock()
			if l.ctx.Err() != nil {
				g.mu.Unlock()
				return
			}
			measured = time.Now()
			g.syncBalanceLocked()
			if l.id != 0 || epoch == g.balance.association {
				g.balance.q[l.id].record(measured, target, ms, reason == "")
			}
			if reason == "" {
				failures = 0
				g.ready[l.id] = l
				state = "ready"
				next = time.Now().Add(time.Minute)
			} else {
				g.ready[l.id] = nil
				failures++
				delay := retryDelay(failures)
				state = fmt.Sprintf("retry:%s:%d:%d", reason, failures, delay)
				next = time.Now().Add(time.Duration(delay) * time.Second)
			}
			g.syncReadyLocked()
			g.mu.Unlock()
			report(state)
		} else if g.extraDue(l, measured, next) {
			epoch := g.signals.association.Load()
			ctx, cancel := context.WithTimeout(context.WithValue(l.ctx, sampleKey{}, true), 5*time.Second)
			var ms float64
			result := probe(ctx, l, hosts[0], &ms)
			cancel()
			measured = time.Now()
			g.mu.Lock()
			g.syncBalanceLocked()
			if (l.id != 0 || epoch == g.balance.association) && g.ready[l.id] == l && g.usable(l) && result == "" {
				g.balance.q[l.id].measure(measured, hosts[0], ms)
			}
			g.mu.Unlock()
		}
		select {
		case <-l.ctx.Done():
			return
		case <-l.recheck:
		case <-tick.C:
		}
	}
}

func (g *group) isReady(l *link) bool { g.mu.Lock(); defer g.mu.Unlock(); return g.ready[l.id] == l }

func (c *stream) SetDeadline(t time.Time) error {
	err := c.Conn.SetDeadline(t)
	if err == nil {
		c.owner.interrupt(-1, t)
	}
	return err
}

func (c *stream) SetReadDeadline(t time.Time) error {
	err := c.Conn.SetReadDeadline(t)
	if err == nil {
		c.owner.interrupt(0, t)
	}
	return err
}

func (c *stream) SetWriteDeadline(t time.Time) error {
	err := c.Conn.SetWriteDeadline(t)
	if err == nil {
		c.owner.interrupt(1, t)
	}
	return err
}

func (c *packets) SetDeadline(t time.Time) error {
	err := c.PacketConn.SetDeadline(t)
	if err == nil {
		c.owner.interrupt(-1, t)
	}
	return err
}

func (c *packets) SetReadDeadline(t time.Time) error {
	err := c.PacketConn.SetReadDeadline(t)
	if err == nil {
		c.owner.interrupt(0, t)
	}
	return err
}

func (c *packets) SetWriteDeadline(t time.Time) error {
	err := c.PacketConn.SetWriteDeadline(t)
	if err == nil {
		c.owner.interrupt(1, t)
	}
	return err
}
