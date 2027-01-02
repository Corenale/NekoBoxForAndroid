package multipath

import (
	"math"
	"time"
)

const (
	learn = 1 << iota
	aware
	fastDrop
	gradual
)
const (
	unknown = iota
	normal
	elevated
	suspected
	congested
	severe
	recovering
)
const (
	idle = iota
	download
	upload
	mixed
)

func (s *Signals) ConfigureSmart(flags, preference int32) {
	s.smart.Store(uint32(flags&15) | uint32(preference&3)<<8)
	s.Notify()
}

type directionRate struct {
	Typical, Recent, Confidence float64
	Count, Age                  int
	last                        time.Time
	active                      float64
	run, low                    int
}

func (r *directionRate) observe(now time.Time, rate float64, active int64) {
	if !r.last.IsZero() {
		r.Age = int(now.Sub(r.last).Seconds())
		r.Confidence = min(1, float64(r.Count)/15) * math.Max(0, 1-float64(r.Age)/180)
		if r.Age > 900 {
			*r = directionRate{}
		}
	}
	if active < 2 || rate < .35 {
		r.run = 0
		r.low = 0
		return
	}
	r.run++
	if r.run < 4 {
		return
	}
	if r.Count == 0 {
		r.Typical = rate
		r.active = float64(active)
	}
	if r.last.IsZero() || r.Age > 20 {
		r.Recent = rate
	}
	dt := min(2., max(.1, now.Sub(r.last).Seconds()))
	r.Recent += (rate - r.Recent) * (1 - math.Exp(-dt/20))
	comparable := float64(active) >= .75*r.active && float64(active) <= 1.5*r.active
	if comparable && rate < .45*r.Typical && r.Confidence > .6 {
		r.low++
	} else {
		r.low = 0
	}
	alpha := 1 - math.Exp(-dt/180)
	r.Typical += (max(.4*r.Typical, min(rate, 2*r.Typical)) - r.Typical) * alpha
	r.active += (float64(active) - r.active) * alpha
	r.last = now
	r.Count++
	r.Age = 0
	r.Confidence = min(1, float64(r.Count)/15)
}

type monitor struct {
	BaselineExpired                                                        bool
	Usage                                                                  usage
	Rates                                                                  [2]directionRate
	Direction, State, Category                                             int
	Latencies                                                              [4]float64
	Counts                                                                 [4]int
	Increase, Relative, TypicalJitter, RecentJitter, HistoricalReliability float64
	BaselineConfidence, JitterConfidence, ReliabilityConfidence            float64
	Since, LastDegradation                                                 int
}
type learner struct {
	bound [2]bool
	monitor
	host                                                  string
	lastProbe, lastFailure, changed, degraded, lastSample time.Time
	observed                                              [4]time.Time
	candidate, sequence, bad, good                        int
	rate                                                  [2]float64
	successes, failures                                   int
	stableMean, stableJitter                              float64
}

func (l *learner) traffic(now time.Time, down, up float64, u usage) {
	l.lastSample = now
	l.rate = [2]float64{down, up}
	d := mixed
	switch {
	case down+up < .05:
		d = idle
	case down > 2*up:
		d = download
	case up > 2*down:
		d = upload
	}
	if l.candidate != d {
		l.candidate = d
		l.sequence = 0
	}
	l.sequence++
	if l.sequence >= 3 {
		l.Direction = d
	}
	for i, r := range l.rate {
		if l.bound[i] || d != mixed && d != i+1 {
			r = 0
		}
		l.Rates[i].observe(now, r, u.Active)
	}
	// Bound the utilization term. No descriptor-only congestion penalty.
	use := 0.
	for i, r := range l.Rates {
		if r.Typical > 0 {
			use = max(use, r.Confidence*min(1, l.rate[i]/r.Typical))
		}
	}
	u.Effective += use
	l.Usage = u
}
func (l *learner) transition(now time.Time, state int) {
	if l.State == state {
		return
	}
	if state >= congested && state <= severe {
		l.degraded = now
	}
	l.State = state
	l.changed = now
}
func (l *learner) analyse(now time.Time, q quality) {
	if l.host != q.host && q.host != "" {
		*l = learner{host: q.host, monitor: monitor{Direction: l.Direction, Usage: l.Usage}, sequence: l.sequence, candidate: l.candidate, rate: l.rate, lastSample: l.lastSample}
	}
	for i, t := range l.observed {
		if !t.IsZero() && now.Sub(t) > 15*time.Minute {
			if i == idle {
				l.BaselineExpired = true
			}
			l.Counts[i] = 0
			l.Latencies[i] = 0
		}
	}
	if q.Success+q.Failure > 0 {
		l.HistoricalReliability = 100 * float64(q.Success) / float64(q.Success+q.Failure)
		l.ReliabilityConfidence = min(1, float64(q.Success+q.Failure)/10)
	}
	if q.Failure > l.failures {
		l.lastFailure = now
	}
	l.failures = q.Failure
	if !l.changed.IsZero() {
		l.Since = int(now.Sub(l.changed).Seconds())
	}
	l.LastDegradation = -1
	if !l.degraded.IsZero() {
		l.LastDegradation = int(now.Sub(l.degraded).Seconds())
	}
	if l.Counts[idle] == 0 {
		l.stableMean, l.stableJitter, l.TypicalJitter = 0, 0, 0
	}
	if l.Counts[idle] < 3 || now.Sub(q.measured) > 120*time.Second {
		l.transition(now, unknown)
		l.bad = 0
		l.good = 0
		l.Category = 0
		l.Increase = 0
		l.Relative = 0
	}
	l.BaselineConfidence = min(1, float64(l.Counts[0])/5) * max(0, 1-now.Sub(l.observed[0]).Seconds()/900)
	l.JitterConfidence = max(0, min(1, float64(q.Count-1)/4)) * max(0, 1-now.Sub(q.measured).Seconds()/120)
	if q.measured.IsZero() || q.measured == l.lastProbe || now.Sub(q.measured) > 5*time.Second {
		return
	}
	l.lastProbe = q.measured
	if l.sequence < 3 || now.Sub(l.lastSample) > 3*time.Second {
		return
	}
	d := l.Direction
	// A low-volume probe can clear a previous incident. It cannot
	// establish a loaded baseline or imply a capacity reduction.
	light := d != idle && l.rate[0]+l.rate[1] < .35
	base := l.Latencies[0]
	if q.Count >= 2 {
		if l.TypicalJitter == 0 {
			l.TypicalJitter = q.Jitter
		}
		l.RecentJitter = q.Jitter
	}
	if !light && (d != idle || l.rate[0]+l.rate[1] == 0 || l.Usage.Active == 0 && l.Usage.Light == 0) {
		if l.Counts[d] == 0 {
			l.Latencies[d] = q.Last
		} else {
			x := l.Latencies[d]
			l.Latencies[d] += .25 * (min(2*x, max(.5*x, q.Last)) - x)
		}
		l.observed[d] = q.measured
		l.Counts[d]++
		if d == idle {
			l.BaselineExpired = false
		}
	}
	if l.Counts[0] < 3 {
		return
	}
	if base == 0 {
		base = l.Latencies[0]
	}
	if l.stableMean == 0 {
		l.stableMean = base
	}
	delta := q.Last - base
	large := delta >= max(60., base*.5)
	high := delta >= max(150., base)
	extreme := delta >= max(300., base*2)
	jitter := q.Jitter > max(35., 2*l.TypicalJitter)
	slow := max(l.Rates[0].low, l.Rates[1].low) >= 5
	l.Category = 0
	if !light && d != idle && l.Counts[d] >= 2 {
		l.Increase = l.Latencies[d] - base
		l.Relative = 100 * l.Increase / base
		l.Category = 1
		for _, limit := range []float64{max(60., base*.5), max(150., base), max(300., base*2)} {
			if l.Increase >= limit {
				l.Category++
			}
		}
	}
	if !large {
		l.TypicalJitter += .08 * (q.Jitter - l.TypicalJitter)
		l.stableMean += .25 * (q.Last - l.stableMean)
		l.stableJitter += .25 * (math.Abs(q.Last-l.stableMean) - l.stableJitter)
	}
	if large || slow && (jitter || now.Sub(l.lastFailure) < time.Minute) {
		l.good = 0
		l.bad++
		switch {
		case l.bad >= 3 && extreme:
			l.transition(now, severe)
		case l.bad >= 3 && (high || jitter || slow || now.Sub(l.lastFailure) < time.Minute):
			l.transition(now, congested)
		case l.bad >= 2:
			l.transition(now, suspected)
		default:
			l.transition(now, elevated)
		}
	} else {
		l.bad = 0
		l.good++
		if (l.State == congested || l.State == severe || l.State == recovering) && l.good < 3 {
			l.transition(now, recovering)
		} else {
			l.transition(now, normal)
		}
	}
}

type decision struct {
	Raw                             [5][2]float64
	Contribution                    [5]float64
	Target, Limit, Floor            int
	Limited, Recovery, FloorApplied bool
	Download, Upload, Ratio         float64
	Metrics                         [5]float64
}

func (b *scheduler) enabled(flag uint32) bool {
	return b.cfg.Strategy == adaptive && b.options&learn != 0 && b.options&flag != 0
}
func (b *scheduler) directional(metrics *[5]float64) {
	a, c := b.learners[0], b.learners[1]
	d := &b.decision
	preference := b.options >> 8
	ratio := .5
	if preference == 0 {
		down, up := a.rate[0]+c.rate[0], a.rate[1]+c.rate[1]
		if down > 2*up && (a.Direction == download || c.Direction == download) {
			ratio = .85
		}
		if up > 2*down && (a.Direction == upload || c.Direction == upload) {
			ratio = .15
		}
	} else if preference == 1 {
		ratio = .85
	} else if preference == 2 {
		ratio = .15
	}
	d.Ratio = ratio
	parts := [2]float64{.5, .5}
	learned := false
	d.Download = -1
	d.Upload = -1
	for i, x := range a.Rates {
		y := c.Rates[i]
		if min(x.Count, y.Count) >= 5 {
			learned = true
			trust := min(x.Confidence, y.Confidence)
			if trust <= 0 {
				continue
			}
			f := fraction(.7*x.Recent+.3*x.Typical, .7*y.Recent+.3*y.Typical)
			parts[i] += (f - .5) * trust
			if i == 0 {
				d.Download = 100 * parts[i]
			} else {
				d.Upload = 100 * parts[i]
			}
		}
	}
	if learned {
		d.Raw[0] = [2]float64{-1, -1}
		metrics[0] = ratio*parts[0] + (1-ratio)*parts[1]
	}
	d.Raw[4] = [2]float64{a.Usage.Effective, c.Usage.Effective}
	metrics[4] = fraction(1+c.Usage.Effective, 1+a.Usage.Effective)
}
func (b *scheduler) penalty(i int) int {
	if !b.enabled(aware) || b.learners[i].bound[0] || b.learners[i].bound[1] {
		return 0
	}
	switch b.learners[i].State {
	case congested:
		return 15
	case severe:
		return 30
	}
	return 0
}
