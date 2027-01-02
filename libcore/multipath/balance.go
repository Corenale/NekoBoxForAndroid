package multipath

import (
	"encoding/json"
	"math"
	"time"
)

// These wire values are also used by BalanceSettings on Android.
const (
	roundRobin = iota
	adaptive
	latency
	least
	weighted
)

type settingsBalance struct{ Strategy, Preset, Wifi, Interval, Minimum int }

func (s *Signals) ConfigureBalance(strategy, preset, wifi, interval, minimum int32) {
	c := settingsBalance{int(strategy), int(preset), int(wifi), int(interval), int(minimum)}
	if c.Strategy < 0 || c.Strategy > weighted || c.Preset < 0 || c.Preset > 2 || c.Wifi < 1 || c.Wifi > 99 || c.Minimum < 1 || c.Minimum > 49 || (interval != 10 && interval != 30 && interval != 60) {
		c = settingsBalance{0, 1, 50, 30, 10}
	}
	s.config.Store(&c)
	s.Notify()
}

func (s *Signals) InvalidateWifiMetrics() {
	s.association.Add(1)
	s.Notify()
}

// SSID/BSSID can change without a new Android handle. Discard scores without
// tearing down an otherwise permitted VPN transport or resetting its totals.
func (g *group) syncBalanceLocked() {
	if g.signals == nil {
		return
	}
	b := &g.balance
	if options := g.signals.smart.Load(); options != b.options {
		if options&learn != b.options&learn {
			b.learners = [2]learner{}
		}
		b.returning = 0
		b.options = options
		b.last = time.Time{}
		b.ramp = 0
	}
	if epoch := g.signals.association.Load(); epoch != b.association {
		b.association = epoch
		b.returning = 0
		b.reset(0, b.q[0].Generation)
		g.windows[0].last = time.Time{}
	}
	if c := g.signals.config.Load(); c != nil && b.applied != c {
		b.applied = c
		b.configure(*c)
	}
}

type sampleKey struct{}
type quality struct {
	Generation                      int64
	Last, Mean, Jitter, Min, Max    float64
	Count, Success, Failure, Streak int
	Down, Up                        float64
	Samples                         int
	host                            string
	measured, loaded, recovered     time.Time
	failureEWMA                     float64
}

func (q *quality) record(now time.Time, host string, ms float64, ok bool) {
	if !ok {
		q.Failure++
		q.Streak++
		q.failureEWMA = .75*q.failureEWMA + .25
		return
	}
	if q.Streak > 0 {
		q.recovered = now
	}
	q.Success++
	q.Streak = 0
	q.failureEWMA *= .75
	q.measure(now, host, ms)
}
func (q *quality) measure(now time.Time, host string, ms float64) {
	if ms <= 0 {
		return
	}
	if q.host != host || now.Sub(q.measured) > 120*time.Second {
		q.Count = 0
	}
	if q.Count == 0 {
		q.Min = ms
		q.Max = ms
		q.Mean = ms
		q.Jitter = 0
	} else {
		q.Min = min(q.Min, ms)
		q.Max = max(q.Max, ms)
		q.Mean += .25 * (ms - q.Mean)
		delta := math.Abs(ms - q.Last)
		if q.Count == 1 {
			q.Jitter = delta
		} else {
			q.Jitter += .25 * (delta - q.Jitter)
		}
	}
	q.Count++
	q.Last = ms
	q.host = host
	q.measured = now
}
func (q *quality) observe(now time.Time, down, up float64, active int64) {
	// Do not infer capacity from idle links or a single transfer.
	if active < 2 || down+up < 1 {
		return
	}
	if now.Sub(q.loaded) > 5*time.Second {
		q.Samples = 0
	}
	if q.Samples == 0 {
		q.Down = down
		q.Up = up
	} else {
		q.Down += .2 * (down - q.Down)
		q.Up += .2 * (up - q.Up)
	}
	q.Samples++
	q.loaded = now
}
func (q quality) reliability(now time.Time) float64 {
	r := (1 - q.failureEWMA) / (1 + .25*float64(q.Streak))
	if age := now.Sub(q.recovered).Seconds(); age < 60 {
		r *= .6 + .4*age/60
	}
	return r
}

type evidence struct {
	bound            [2][2]bool
	effective        [2]float64
	states           [2]int
	loads            [2]int64
	measured, loaded [2]time.Time
	failure          [2]int
	expired          [2]bool
}
type scheduler struct {
	options     uint32
	learners    [2]learner
	decision    decision
	ramp        int
	accelerated [2]time.Time

	applied              *settingsBalance
	prior                evidence
	association          uint64
	cfg                  settingsBalance
	q                    [2]quality
	weight, credit, fast int
	score, confidence    int
	reason               string
	last, traffic        time.Time
	both, valid          bool
	returning            int
}

var coefficients = [3][5]float64{{50, 15, 5, 20, 10}, {30, 25, 10, 25, 10}, {10, 40, 25, 20, 5}}

func fraction(a, b float64) float64 {
	if a+b <= 0 {
		return .5
	}
	return a / (a + b)
}
func (b *scheduler) reset(i int32, gen int64) {
	// A pending return survives replacement of the missing side only.
	if b.returning != 1-2*int(i) {
		b.returning = 0
	}
	b.ramp = 0
	b.accelerated[i] = time.Time{}
	b.decision = decision{}
	b.q[i] = quality{Generation: gen}
	b.learners[i] = learner{}
	b.both = false
	b.valid = false
	b.fast = 0
	b.credit = 0
	b.weight = 50
	b.last = time.Time{}
}
func (b *scheduler) configure(c settingsBalance) {
	if b.cfg == c {
		return
	}
	b.decision = decision{}
	b.cfg = c
	b.ramp = 0
	b.returning = 0
	b.credit = 0
	b.fast = 0
	b.last = time.Time{}
	b.weight = 50
	b.valid = false
	b.both = false
}

// compare returns Wi-Fi's relative score. Both sides must have comparable
// evidence; asymmetric traffic alone cannot improve either channel's score.
func (b *scheduler) compare(now time.Time, load [2]int64) (int, bool) {
	a, c := b.q[0], b.q[1]
	if b.enabled(aware) {
		for i, q := range []*quality{&a, &c} {
			l := &b.learners[i]
			if l.stableMean > 0 && l.State != unknown {
				q.Mean = l.stableMean
				q.Jitter = l.stableJitter
			}
		}
	}
	age := max(now.Sub(a.measured), now.Sub(c.measured)).Seconds()
	probes := min(a.Count, c.Count) >= 2 && a.host == c.host && age < 120
	rates := min(a.Samples, c.Samples) >= 3 && math.Abs(a.loaded.Sub(c.loaded).Seconds()) <= 3 && max(now.Sub(a.loaded), now.Sub(c.loaded)) <= 30*time.Second
	b.fast = 0
	b.confidence = 0
	if !probes && !rates {
		b.reason = "collect"
		return 50, false
	}
	var metrics [5]float64
	for i := range metrics {
		b.decision.Raw[i] = [2]float64{-1, -1}
	}
	b.decision.Raw[3] = [2]float64{a.reliability(now), c.reliability(now)}
	b.decision.Raw[4] = [2]float64{float64(load[0]), float64(load[1])}
	for i := range metrics {
		metrics[i] = .5
	}
	if rates {
		b.decision.Raw[0] = [2]float64{a.Down + a.Up, c.Down + c.Up}
		metrics[0] = fraction(a.Down+a.Up, c.Down+c.Up)
		b.confidence += 40
	}
	if probes {
		b.decision.Raw[1] = [2]float64{a.Mean, c.Mean}
		b.decision.Raw[2] = [2]float64{a.Jitter, c.Jitter}
		trust := min(1., (120-age)/30)
		metrics[1] += (fraction(c.Mean, a.Mean) - .5) * trust
		metrics[2] += (fraction(c.Jitter+1, a.Jitter+1) - .5) * trust
		b.confidence += int(60 * trust)
		x, y := a.Mean+a.Jitter, c.Mean+c.Jitter
		margin := max(5., .1*min(x, y))
		if x+margin < y {
			b.fast = 1
		} else if y+margin < x {
			b.fast = -1
		}
	}
	metrics[3] = fraction(a.reliability(now), c.reliability(now))
	metrics[4] = fraction(1+float64(load[1]), 1+float64(load[0]))
	if b.enabled(learn) {
		b.directional(&metrics)
	}
	b.decision.Metrics = metrics
	var score, largest float64
	b.reason = "equal"
	for i, w := range coefficients[b.cfg.Preset] {
		b.decision.Contribution[i] = w * (metrics[i] - .5)
		score += w * metrics[i]
		if impact := math.Abs(metrics[i]-.5) * w; impact > largest {
			largest = impact
			b.reason = [5]string{"rate", "delay", "jitter", "reliability", "load"}[i]
		}
	}
	return int(math.Round(score)), true
}
func (b *scheduler) update(now time.Time, available [2]bool, load [2]int64) {
	if !available[0] || !available[1] {
		b.ramp = 0
		b.decision = decision{}
		if !available[0] && !available[1] {
			b.returning = 0
		}
		if (b.both || b.returning != 0) && available[0] != available[1] {
			b.ramp = 0
			b.returning = 1
			if available[0] {
				b.returning = -1
			}
		}
		b.both = false
		b.valid = false
		b.fast = 0
		b.credit = 0
		b.last = time.Time{}
		return
	}
	if !b.last.IsZero() && now.Sub(b.last) < 5*time.Second {
		return
	}
	// Avoid repeatedly rescoring an idle pair. Age remains an input during
	// recovery, freshness decay and the transition to stale observations.
	current := evidence{loads: load}
	evolving := false
	for i, q := range b.q {
		if b.enabled(learn) {
			l := &b.learners[i]
			current.bound[i] = l.bound
			current.effective[i] = l.Usage.Effective
			current.states[i] = l.State
			for _, r := range l.Rates {
				if r.Count > 0 && r.Age <= 185 {
					evolving = true
				}
			}
		}
		current.measured[i] = q.measured
		current.loaded[i] = q.loaded
		current.failure[i] = q.Failure
		current.expired[i] = now.Sub(q.loaded) > 30*time.Second
		age := now.Sub(q.measured)
		if now.Sub(q.recovered) < 60*time.Second || age >= 90*time.Second && (age <= 120*time.Second || b.last.Sub(q.measured) <= 120*time.Second) {
			evolving = true
		}
	}
	unchanged := !b.last.IsZero() && b.prior == current && !evolving
	b.prior = current
	b.last = now
	if !unchanged {
		previous := b.fast
		b.score, b.valid = b.compare(now, load)
		a, c := b.q[0], b.q[1]
		if b.fast == 0 && previous != 0 && min(a.Count, c.Count) >= 2 && a.host == c.host && max(now.Sub(a.measured), now.Sub(c.measured)) <= 120*time.Second {
			x, y := a.Mean+a.Jitter, c.Mean+c.Jitter
			if float64(previous)*(y-x) > max(2., .05*min(x, y)) {
				b.fast = previous
			}
		}
	}
	if !b.valid && !(b.enabled(gradual) && (b.returning != 0 || b.ramp != 0)) {
		b.decision = decision{}
		b.returning = 0
		b.weight = 50
		b.both = true
		return
	}
	floor := b.cfg.Minimum
	if floor == 0 {
		floor = 10
	}
	d := &b.decision
	d.Limit = 10
	d.Floor = floor
	d.Recovery = false
	penalty := b.penalty(1) - b.penalty(0)
	d.Target = max(0, min(100, b.score+penalty))
	target := max(floor, min(100-floor, d.Target))
	d.FloorApplied = target != d.Target
	if b.returning != 0 {
		if b.enabled(gradual) {
			b.ramp = b.returning
		}
		b.weight = floor
		if b.returning < 0 {
			b.weight = 100 - floor
		}
		b.returning = 0
		b.both = true
		d.Recovery = b.ramp != 0
		d.Limited = true
		return
	}
	if !b.both {
		b.weight = 50
	}
	b.both = true
	delta := target - b.weight
	if b.enabled(gradual) && penalty != 0 {
		if penalty < 0 {
			b.ramp = 1
		} else {
			b.ramp = -1
		}
	}
	degraded := 0
	if penalty > 0 {
		degraded = 1
	}
	sample := b.learners[degraded].lastProbe
	if b.enabled(fastDrop) && delta*penalty > 0 && sample.After(b.accelerated[degraded]) {
		b.accelerated[degraded] = sample
		d.Limit = 15
		if absPenalty := math.Abs(float64(penalty)); absPenalty >= 30 {
			d.Limit = 25
		}
	}
	if b.enabled(gradual) && b.ramp != 0 && delta*b.ramp > 0 {
		d.Limit = 5
		d.Recovery = true
	}
	if delta >= 3 || delta <= -3 {
		b.weight += max(-d.Limit, min(d.Limit, delta))
	}
	d.Limited = b.weight != target
	if penalty == 0 && math.Abs(float64(target-b.weight)) < 3 {
		b.ramp = 0
	}

}
func (b *scheduler) share(load [2]int64) int {
	switch b.cfg.Strategy {
	case weighted:
		return b.cfg.Wifi
	case adaptive:
		if b.valid || b.ramp != 0 {
			return b.weight
		}
	case latency:
		return 50 + 50*b.fast
	case least:
		if load[0] < load[1] {
			return 100
		}
		if load[1] < load[0] {
			return 0
		}
	}
	return 50
}
func (b *scheduler) choose(next int, load [2]int64) int {
	share := b.share(load)
	if share == 50 {
		return next
	}
	if share == 100 {
		return 0
	}
	if share == 0 {
		return 1
	}
	// Two-channel smooth WRR, with the second accumulator equal to -credit.
	b.credit += share
	if b.credit >= 50 {
		b.credit -= 100
		return 0
	}
	return 1
}

type channelView struct {
	Monitor monitor
	quality
	Age, Weight, Score, Confidence int
	AgeMillis                      int64
	RateAge                        int
	New                            int64
}
type balanceView struct {
	Limiter                             *limitView `json:",omitempty"`
	Decision                            decision
	Closed, Cancelled, Retiring, Stalls int64
	Saving                              bool
	association                         uint64
	Channels                            [2]channelView
	Reason                              string
	Strategy, Preset                    int
}

func (s *Signals) BalanceSnapshot() string {
	v := s.view.Load()
	if v == nil || v.association != s.association.Load() {
		return "{}"
	}
	copy := *v
	if copy.Limiter != nil {
		s.limiter.mu.Lock()
		if s.limiter.cfg.Mode == 0 {
			copy.Limiter = nil
		}
		s.limiter.mu.Unlock()
	}
	for i := range copy.Channels {
		c := &copy.Channels[i]
		if c.Count > 0 {
			c.AgeMillis = time.Since(c.measured).Milliseconds()
			c.Age = int(c.AgeMillis / 1000)
		}
	}
	data, _ := json.Marshal(copy)
	return string(data)
}

type rateWindow struct {
	last     time.Time
	down, up int64
	counts   [60]int64
	index    int
}

func (g *group) loads() (load [2]int64) {
	for i, l := range g.ready {
		if l != nil {
			load[i] = g.stats[i].active.Load() + l.opening
		}
	}
	return
}

// Called by the existing channel-zero observer, including when Wi-Fi is off.
func (g *group) refreshBalance(now time.Time) {
	g.mu.Lock()
	defer g.mu.Unlock()
	b := &g.balance
	g.syncBalanceLocked()
	v := &balanceView{association: b.association, Strategy: b.cfg.Strategy, Preset: b.cfg.Preset}
	var live [2]bool
	load := g.loads()
	for i := range 2 {
		live[i] = g.usable(g.ready[i])
		w := &g.windows[i]
		down, up := g.stats[i].down.Load(), g.stats[i].up.Load()
		if dt := now.Sub(w.last).Seconds(); dt >= .9 {
			if !w.last.IsZero() && live[i] {
				var u usage
				if l := g.ready[i]; l != nil {
					u = l.sampleUsage(now)
				}
				delta := down - w.down + up - w.up
				if delta >= 4096 || delta > 0 && !b.enabled(learn) {
					b.traffic = now
				}
				rx, tx := float64(down-w.down)*8e-6/dt, float64(up-w.up)*8e-6/dt
				active := g.stats[i].active.Load()
				mask := g.signals.limiter.mask.Load()
				for d := range 2 {
					b.learners[i].bound[d] = mask&(1<<d|1<<(2+2*i+d)) != 0
				}
				if b.options&learn == 0 {
					b.learners[i].rate = [2]float64{rx, tx}
				}
				if b.options&learn != 0 {
					b.learners[i].traffic(now, rx, tx, u)
					if b.enabled(learn) {
						active = u.Active
					}
				} else {
					b.learners[i].Usage = u
				}
				if !b.learners[i].bound[0] && !b.learners[i].bound[1] {
					b.q[i].observe(now, rx, tx, active)
				}
			}
			w.last = now
			w.down = down
			w.up = up
		}
		if b.options&learn != 0 {
			b.learners[i].analyse(now, b.q[i])
		}
		v.Closed += g.stats[i].closed.Load()
		v.Stalls += g.stats[i].stalls.Load()
		second := int(now.Sub(g.signals.start) / time.Second)
		for w.index < second && w.index+60 >= second {
			w.index++
			w.counts[w.index%60] = 0
		}
		if w.index < second {
			w.counts = [60]int64{}
			w.index = second
		}
		for _, n := range w.counts {
			v.Channels[i].New += n
		}
	}
	v.Limiter = g.signals.limiter.refresh(now, b, live)
	b.update(now, live, load)
	v.Saving = now.Sub(b.traffic) > 60*time.Second && now.Sub(g.signals.start) > 60*time.Second
	v.Decision = b.decision
	v.Cancelled = g.signals.cancelled.Load()
	v.Retiring = g.signals.retiring.Load()
	v.Reason = b.reason
	share := b.share(load)
	pref := g.platform.Preferred()
	switch {
	case !live[0]:
		share = 0
		v.Reason = "availability"
	case !live[1]:
		share = 100
		v.Reason = "availability"
	case pref == 0 || pref == 1:
		share = 100 - 100*int(pref)
		v.Reason = "policy"
	case b.cfg.Strategy == weighted:
		v.Reason = "manual"
	case b.cfg.Strategy == roundRobin:
		v.Reason = "rotation"
	case b.cfg.Strategy == least:
		v.Reason = "load"
	case b.cfg.Strategy == latency:
		if b.fast == 0 {
			v.Reason = "tie"
		} else {
			v.Reason = "delay"
		}
	}
	for i := range 2 {
		c := &v.Channels[i]
		c.quality = b.q[i]
		c.Monitor = b.learners[i].monitor
		c.Monitor.Usage.Leases = g.stats[i].leases.Load()
		c.Monitor.Usage.Closing = g.stats[i].closing.Load()
		if g.ready[i] == nil {
			c.Monitor.Usage = usage{Leases: c.Monitor.Usage.Leases, Closing: c.Monitor.Usage.Closing}
		}
		c.RateAge = int(now.Sub(c.loaded).Seconds())
		c.Age = -1
		c.Score = -1
		if c.Count > 0 {
			c.AgeMillis = max(int64(0), now.Sub(c.measured).Milliseconds())
			c.Age = int(c.AgeMillis / 1000)
		}
		if b.valid {
			c.Confidence = b.confidence
			c.Score = b.score
			if i == 1 {
				c.Score = 100 - b.score
			}
		}
		if live[i] {
			c.Weight = share
			if i == 1 {
				c.Weight = 100 - share
			}
		}
	}
	g.signals.view.Store(v)
}

// Extra samples never change the health schedule or wake released links.
func (g *group) extraDue(l *link, last, next time.Time) bool {
	g.mu.Lock()
	defer g.mu.Unlock()
	c := g.balance.cfg
	if (c.Strategy != adaptive && c.Strategy != latency) || c.Interval >= 60 || time.Since(last) < time.Duration(c.Interval)*time.Second || time.Until(next) < 6*time.Second {
		return false
	}
	return time.Since(g.balance.traffic) < 10*time.Second && g.platform.Preferred() < 0 && g.ready[l.id] == l && g.usable(l) && g.usable(g.ready[1-l.id])
}
