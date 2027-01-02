package multipath

import (
	"encoding/json"
	"os"
	"runtime"
	"sync/atomic"
	"time"
)

// No clock, lock or allocation on the data path. Only the sampler touches
// last/blocked/suspect, under link.mu.
type activity struct {
	sampled, light time.Time
	regular        int
	meaningful     bool
	bytes          atomic.Int64
	writers        atomic.Int32
	udp            atomic.Bool
	last, blocked  time.Time
	suspect        bool
}
type usage struct {
	Open, Opening, Active, Light, Idle, LongIdle, Stalled, Closing, RecentBytes int64
	TCP, UDP, Leases                                                            int64
	Effective                                                                   float64
}
type lifetime struct {
	closed, closing, stalls, leases atomic.Int64
}

func (l *link) sampleUsage(now time.Time) usage {
	l.mu.Lock()
	defer l.mu.Unlock()
	u := usage{Opening: l.opening, Closing: l.stats.closing.Load(), Leases: l.stats.leases.Load()}
	for c := range l.live {
		if !c.logical {
			continue
		}
		u.Open++
		if c.udp.Load() {
			u.UDP++
		} else {
			u.TCP++
		}
		n := c.bytes.Swap(0)
		u.RecentBytes += n
		dt := now.Sub(c.sampled)
		if c.sampled.IsZero() {
			dt = time.Second
		}
		c.sampled = now
		if dt > 2500*time.Millisecond || n == 0 {
			c.regular = 0
		} else if dt >= 500*time.Millisecond {
			c.regular = min(3, c.regular+1)
			if c.regular >= 3 {
				c.light = now
			}
		}
		if n >= int64(4096*max(.5, dt.Seconds())) && dt <= 2500*time.Millisecond {
			c.meaningful = true
			c.last = now
		}
		if c.writers.Load() == 0 || n > 0 {
			c.blocked = time.Time{}
			c.suspect = false
		} else if c.blocked.IsZero() {
			c.blocked = now
		} else if now.Sub(c.blocked) >= 60*time.Second && !c.suspect {
			c.suspect = true
			l.stats.stalls.Add(1)
		}
		switch {
		case c.suspect:
			u.Stalled++
		case c.meaningful && now.Sub(c.last) < 5*time.Second:
			u.Active++
		case !c.light.IsZero() && now.Sub(c.light) < 5*time.Second:
			u.Light++
		case now.Sub(c.last) >= 60*time.Second && (c.light.IsZero() || now.Sub(c.light) >= 60*time.Second):
			u.LongIdle++
		default:
			u.Idle++
		}
	}
	// Idle descriptors collectively contribute less than one active stream.
	u.Effective = float64(u.Opening+u.Active) + min(.5, .1*float64(u.Idle)) + min(1., .2*float64(u.Light))
	return u
}

type resources struct {
	Alloc, InUse uint64
	Routines, FD int
}

func (s *Signals) ResourceSnapshot() string {
	var m runtime.MemStats
	runtime.ReadMemStats(&m)
	r := resources{m.HeapAlloc, m.HeapInuse, runtime.NumGoroutine(), -1}
	if f, e := os.ReadDir("/proc/self/fd"); e == nil {
		r.FD = len(f)
	}
	data, _ := json.Marshal(r)
	return string(data)
}
