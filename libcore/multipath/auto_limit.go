package multipath

import "time"

// All adaptive state is owned by the existing observer under limiter.mu.
type rateView struct {
	Capacity, Confidence, Observed, Applied, Utilization float64
	Bound, Saturated                                     bool
	State, Reason                                        int
	Age, Cooldown, Seconds                               int64
}
type control struct {
	rateView
	change, probe, started, until time.Time
	duration                      time.Duration
	initial                       float64
	strikes, good                 int
	generation                    int64
	host                          string
}
type limitView struct {
	Mode, Preset  int
	Configured    [6]float64
	Channels      [2][2]rateView
	Waiting, Peak int
}

func (c *control) set(now time.Time, x float64, reason int) {
	if c.Applied == x {
		return
	}
	if c.Applied == 0 {
		c.started = now
	}
	if x == 0 {
		c.duration += now.Sub(c.started)
		c.started = time.Time{}
	}
	c.Applied = x
	c.change = now
	c.Reason = reason
	c.good = 0
}

var fractions = [3][2]float64{{.95, .90}, {.90, .85}, {.85, .75}}

// Never multiply an already limited observation by a preset. If the first
// intervention does not help, release it and pause before reconsidering.
func (c *control) update(now time.Time, cfg limitConfig, i, d int, l *learner, q quality, live bool) {
	if c.generation != q.Generation || c.host != q.host {
		*c = control{generation: q.Generation, host: q.host, rateView: rateView{Age: -1, Reason: 5}}
	}
	rate := l.Rates[d]
	c.Capacity = rate.Typical
	c.Confidence = rate.Confidence
	c.Observed = l.rate[d]
	if cfg.Mode == 1 {
		a, x := cfg.Rates[d], cfg.Rates[2+i*2+d]
		if x == 0 || a > 0 && a < x {
			x = a
		}
		c.set(now, x, 1)
		c.State = 1
		if x == 0 {
			c.State = 0
		}
	} else if cfg.Mode == 2 && cfg.Directions[d] {
		c.adapt(now, cfg.Preset, d, l, q, live)
	}
	c.Bound = c.Applied > 0
	c.Utilization = 0
	if c.Bound {
		c.Utilization = c.Observed / c.Applied
	}
	c.Saturated = c.Utilization >= .9
	c.Seconds = int64(c.duration.Seconds())
	if !c.started.IsZero() {
		c.Seconds += int64(now.Sub(c.started).Seconds())
	}
	if !c.change.IsZero() {
		c.Age = int64(now.Sub(c.change).Seconds())
	} else {
		c.Age = -1
	}
	c.Cooldown = max(0, int64(c.until.Sub(now).Seconds()))
}
func (c *control) adapt(now time.Time, preset, d int, l *learner, q quality, live bool) {
	c.State = 2
	if !live || l.Counts[idle] < 3 || l.State == unknown || l.BaselineConfidence < .15 || now.Sub(q.measured) > 90*time.Second || c.Confidence < .35 || c.Capacity < .01 {
		if c.Applied > 0 {
			c.set(now, 0, 5)
		}
		if c.Capacity > 0 {
			c.State = 8
		}
		c.strikes = 0
		return
	}
	c.State = 3
	if c.Applied > 0 {
		c.State = 5
		if c.Reason == 3 {
			c.State = 7
		}
	}
	if c.probe == l.lastProbe || l.lastProbe.IsZero() || now.Sub(l.lastProbe) > 5*time.Second {
		return
	}
	c.probe = l.lastProbe
	if l.Direction != d+1 && l.Direction != mixed || c.Observed < .35 {
		c.strikes = 0
		if c.Applied > 0 && now.Sub(c.change) >= 30*time.Second {
			c.set(now, 0, 4)
			c.State = 3
		}
		return
	}
	base := l.Latencies[0]
	bad := q.Last-base >= max(60., .5*base)
	if bad {
		c.strikes++
		c.good = 0
	} else {
		c.strikes = 0
		c.good++
	}
	if now.Before(c.until) {
		return
	}
	if c.Applied == 0 {
		if bad {
			c.State = 4
		}
		if c.strikes < 3 || l.State < congested || l.State > severe || l.Counts[l.Direction] < 2 || l.Category < 2 || c.Confidence < .7 || c.Observed < .6*c.Capacity {
			return
		}
		c.initial = q.Last - base
		c.set(now, c.Capacity*fractions[preset][d], 2)
		c.until = now.Add(20 * time.Second)
		c.State = 5
		return
	}
	if bad && q.Last-base >= .9*c.initial {
		c.set(now, 0, 6)
		c.until = now.Add(2 * time.Minute)
		c.State = 3
		c.strikes = 0
	} else if c.good >= 2 && c.Observed >= .8*c.Applied {
		x := c.Applied + .05*c.Capacity
		if x >= .999*c.Capacity {
			c.set(now, 0, 4)
			c.State = 3
		} else {
			c.set(now, x, 3)
			c.State = 6
		}
		c.until = now.Add(15 * time.Second)
	}
}
func (r *limiter) refresh(now time.Time, b *scheduler, live [2]bool) *limitView {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.cfg.Mode == 0 {
		for i := range b.learners {
			b.learners[i].bound = [2]bool{}
		}
		return nil
	}
	v := &limitView{Mode: r.cfg.Mode, Preset: r.cfg.Preset, Configured: r.cfg.Rates, Waiting: r.waiting, Peak: r.peak}
	rates := r.cfg.Rates
	for i := range 2 {
		for d := range 2 {
			c := &r.controllers[i][d]
			c.update(now, r.cfg, i, d, &b.learners[i], b.q[i], live[i] && b.options&learn != 0)
			v.Channels[i][d] = c.rateView
			b.learners[i].bound[d] = c.Bound
			if r.cfg.Mode == 2 {
				rates[2+i*2+d] = c.Applied
			}
		}
	}
	r.apply(now, rates)
	return v
}
