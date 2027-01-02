package multipath

import (
	"encoding/json"
	"math"
	"net"
	"os"
	"sync"
	"sync/atomic"
	"time"
)

// Slots are total down/up, Wi-Fi down/up, mobile down/up. Values are decimal Mbps.
type limitConfig struct {
	Mode, Preset int
	Directions   [2]bool
	Rates        [6]float64
}

type bucket struct {
	rate, tokens float64
	last         time.Time
}

func burst(rate float64) float64 { return max(1024., min(65536., rate*.025)) }
func (b *bucket) refill(now time.Time) {
	if b.rate <= 0 {
		return
	}
	b.tokens = min(burst(b.rate), b.tokens+max(0., now.Sub(b.last).Seconds())*b.rate)
	b.last = now
}

type limiter struct {
	controllers   [2][2]control
	spare         []*time.Timer
	chunk         [2]atomic.Int32
	mask          atomic.Uint32
	mu            sync.Mutex
	cfg           limitConfig
	buckets       [6]bucket
	changed       chan struct{}
	waiting, peak int
	queue         [2][]*paceWaiter
}

func (r *limiter) notify() {
	if r.changed != nil {
		close(r.changed)
		r.changed = nil
	}
}
func (r *limiter) apply(now time.Time, rates [6]float64) {
	var mask uint32
	for i, x := range rates {
		b := &r.buckets[i]
		rate := x * 125000
		if b.rate != rate {
			r.notify()
			b.refill(now)
			credit := min(b.tokens, burst(rate))
			if rate == 0 {
				credit = 0
			}
			*b = bucket{rate: rate, last: now, tokens: credit}
		}
		if rate > 0 {
			mask |= 1 << i
		}
	}
	for i := range 2 {
		n := 16384
		for _, rate := range []float64{rates[1], rates[3+i*2]} {
			if rate > 0 {
				n = min(n, max(256, int(rate*125000*.025)))
			}
		}
		r.chunk[i].Store(int32(n))
	}
	r.mask.Store(mask)
}
func (s *Signals) ConfigureLimiter(raw string) {
	var c limitConfig
	if json.Unmarshal([]byte(raw), &c) != nil || c.Mode < 0 || c.Mode > 2 || c.Preset < 0 || c.Preset > 2 {
		return
	}
	for i, x := range c.Rates {
		if x < 0 || x > 100000 || x > 0 && x < .001 {
			return
		}
		if !c.Directions[i%2] || c.Mode != 1 {
			c.Rates[i] = 0
		}
	}
	r := &s.limiter
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.cfg == c {
		return
	}
	r.controllers = [2][2]control{}
	r.cfg = c
	r.apply(time.Now(), c.Rates)
	s.Notify()
}

// The limiter lock protects deadline changes and close notifications, including
// deadlines set while disabled. No goroutine owns a queue of user buffers.
type paceState struct {
	deadlines [2]time.Time
	wake      chan struct{}
}

func (c *lease) interrupt(d int, t time.Time) {
	if !c.logical || c.l.signals == nil {
		return
	}
	r := &c.l.signals.limiter
	r.mu.Lock()
	if d == -2 {
		c.paceClosed = true
	} else {
		for i := range 2 {
			if d == -1 || i == d {
				if c.pace == nil {
					c.pace = &paceState{}
				}
				c.pace.deadlines[i] = t
			}
		}
	}
	if c.pace != nil && c.pace.wake != nil {
		close(c.pace.wake)
		c.pace.wake = nil
	}
	r.mu.Unlock()
}
func (c *lease) limited(d int) bool {
	return c.logical && c.l.signals != nil && c.l.signals.limiter.mask.Load()&(1<<d|1<<(2+2*int(c.l.id)+d)) != 0
}

// FIFO within each link and direction. The oldest locally eligible head
// has first claim on the shared bucket. A slow private bucket cannot
// block the other link. Rotate after each burst of a large datagram.
type paceWaiter struct {
	index, remaining int
	turn             chan struct{}
}

func (r *limiter) amount(d, idx, n int) float64 {
	a := float64(n)
	for _, i := range [2]int{d, idx} {
		if rate := r.buckets[i].rate; rate > 0 {
			a = min(a, math.Floor(burst(rate)))
		}
	}
	return a
}
func (r *limiter) blocked(now time.Time, d, idx int, self *paceWaiter) bool {
	var checkedOther bool
	for _, w := range r.queue[d] {
		if w == self {
			break
		}
		if w.index == idx {
			return true
		}
		if !checkedOther && r.buckets[d].rate > 0 {
			checkedOther = true
			other := &r.buckets[w.index]
			other.refill(now)
			if other.rate == 0 || other.tokens >= r.amount(d, w.index, w.remaining) {
				return true
			}
		}
	}
	return false
}
func (r *limiter) remove(d int, w *paceWaiter) {
	q := r.queue[d]
	for i, v := range q {
		if v != w {
			continue
		}
		copy(q[i:], q[i+1:])
		q[len(q)-1] = nil
		q = q[:len(q)-1]
		r.queue[d] = q
		r.waiting--
		break
	}
	var seen [6]bool
	for _, v := range q {
		if !seen[v.index] {
			seen[v.index] = true
			select {
			case v.turn <- struct{}{}:
			default:
			}
		}
	}
}

// Acquire credit atomically from both buckets. Large datagrams accumulate
// credit in bounded pieces but always issue a single socket operation.
func (c *lease) paceBytes(d, n int) error {
	s := c.l.signals
	r := &s.limiter
	idx := 2 + 2*int(c.l.id) + d
	var timer *time.Timer
	var queued *paceWaiter
	var turn chan struct{}
	defer func() {
		if queued != nil {
			r.mu.Lock()
			r.remove(d, queued)
			r.mu.Unlock()
		}
		if timer != nil {
			timer.Stop()
			r.mu.Lock()
			if len(r.spare) < pendingLimit {
				r.spare = append(r.spare, timer)
			}
			r.mu.Unlock()
		}
	}()
	for n > 0 {
		r.mu.Lock()
		now := time.Now()
		var deadline time.Time
		if c.pace != nil {
			deadline = c.pace.deadlines[d]
		}
		if c.paceClosed {
			r.mu.Unlock()
			return net.ErrClosed
		}
		if err := c.l.ctx.Err(); err != nil {
			r.mu.Unlock()
			return err
		}
		select {
		case <-s.stopped:
			r.mu.Unlock()
			return net.ErrClosed
		default:
		}
		if !deadline.IsZero() && !now.Before(deadline) {
			r.mu.Unlock()
			return os.ErrDeadlineExceeded
		}
		pair := [2]*bucket{&r.buckets[d], &r.buckets[idx]}
		amount := r.amount(d, idx, n)
		for _, b := range pair {
			b.refill(now)
		}
		blocked := (pair[0].rate > 0 || pair[1].rate > 0) && r.blocked(now, d, idx, queued)
		var wait float64
		for _, b := range pair {
			if b.rate > 0 {
				wait = max(wait, (amount-b.tokens)/b.rate)
			}
		}
		if !blocked && wait <= 0 {
			for _, b := range pair {
				if b.rate > 0 {
					b.tokens -= amount
				}
			}
			if queued != nil {
				r.remove(d, queued)
				queued = nil
			}
			r.mu.Unlock()
			n -= int(amount)
			continue
		}
		if queued == nil && r.waiting >= pendingLimit {
			r.mu.Unlock()
			return queueFull
		}
		if r.changed == nil {
			r.changed = make(chan struct{})
		}
		if timer == nil && len(r.spare) > 0 {
			last := len(r.spare) - 1
			timer = r.spare[last]
			r.spare[last] = nil
			r.spare = r.spare[:last]
		}
		if c.pace == nil {
			c.pace = &paceState{}
		}
		if c.pace.wake == nil {
			c.pace.wake = make(chan struct{})
		}
		changed, wake := r.changed, c.pace.wake
		if queued == nil {
			if turn == nil {
				turn = make(chan struct{}, 1)
			}
			queued = &paceWaiter{idx, n, turn}
			r.queue[d] = append(r.queue[d], queued)
			r.waiting++
			r.peak = max(r.peak, r.waiting)
		}
		r.mu.Unlock()
		delay := max(time.Millisecond, time.Duration(wait*1e9))
		if !deadline.IsZero() {
			delay = min(delay, deadline.Sub(now))
		}
		var tick <-chan time.Time
		if !blocked || !deadline.IsZero() {
			if blocked {
				delay = deadline.Sub(now)
			}
			if timer == nil {
				timer = time.NewTimer(delay)
			} else {
				timer.Reset(delay)
			}
			tick = timer.C
		}
		select {
		case <-tick:
		case <-turn:
		case <-changed:
		case <-wake:
		case <-c.l.ctx.Done():
		case <-s.stopped:
		}
	}
	if turn != nil && c.l.platform != nil && c.l.platform.Generation(c.l.id) != c.l.generation {
		return unavailable
	}
	return nil
}
