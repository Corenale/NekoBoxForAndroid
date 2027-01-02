package multipath

import (
	"fmt"
	"math"
	"testing"
	"time"
)

func TestAutoNeverCompounds(t *testing.T) {
	for preset := range 3 {
		for d := range 2 {
			n := time.Unix(10000, 0)
			var c control
			l := learner{}
			l.Direction = d + 1
			l.Counts[0] = 5
			l.Counts[d+1] = 3
			l.Latencies[0] = 100
			l.BaselineConfidence = 1
			l.Category = 4
			l.State = severe
			l.Rates[d] = directionRate{Typical: 20, Recent: 20, Confidence: 1, Count: 15, last: n}
			cfg := limitConfig{Mode: 2, Preset: preset, Directions: [2]bool{d == 0, d == 1}}
			q := quality{Generation: 1, Last: 700}
			for j := range 3 {
				l.rate[d] = 20
				l.lastProbe = n
				q.measured = n
				for range 4 {
					c.update(n, cfg, 0, d, &l, q, true)
				}
				if j < 2 && c.Applied != 0 {
					t.Fatal("one probe")
				}
				n = n.Add(10 * time.Second)
			}
			initial := 20 * fractions[preset][d]
			if c.Applied != initial {
				t.Fatal(preset, d, c)
			}
			l.bound[d] = true
			var flow [2]float64
			flow[d] = initial
			for range 10 {
				flow[d] = c.Applied
				l.traffic(n, flow[0], flow[1], usage{Active: 4})
				l.lastProbe = n
				q.measured = n
				q.Last = 110
				c.update(n, cfg, 0, d, &l, q, true)
				if c.Capacity != 20 || c.Applied > 0 && c.Applied < initial {
					t.Fatal(c)
				}
				n = n.Add(10 * time.Second)
			}
			if c.Applied != 0 {
				t.Fatal("no recovery", c)
			}
			q.Generation++
			c.update(n, cfg, 0, d, &learner{}, q, true)
			if c.Capacity != 0 || c.Applied != 0 {
				t.Fatal("stale")
			}
		}
	}
}
func TestSimulateLimiter(t *testing.T) {
	for _, name := range []string{"A", "B-down", "B-up", "C", "D", "E", "F", "G"} {
		b := scheduler{options: 15}
		b.configure(settingsBalance{adaptive, 1, 50, 10, 10})
		r := limiter{cfg: limitConfig{Mode: 2, Preset: 1, Directions: [2]bool{true, true}}}
		d := 1
		if name == "B-down" || name == "F" {
			d = 0
		}
		trace := ""
		for sec := -100; sec <= 150; sec++ {
			now := time.Unix(100000+int64(sec), 0)
			for i := range 2 {
				l := &b.learners[i]
				q := &b.q[i]
				base, ms := 100., 120.
				speed := 22.
				if d == 0 {
					speed = 90
				}
				active := int64(4)
				if name == "E" || name == "F" {
					active = 1
				}
				if name == "B-up" || name == "B-down" {
					base = 99
					speed = []float64{87.6, 21.7}[d]
				}
				if name == "C" {
					speed = 25
				}
				if name == "G" && i == 0 {
					speed = 10
				}
				if sec < -45 {
					speed = 0
					ms = base
					active = 0
				}
				if sec >= 0 && sec < 90 && (i == 0 || name == "D") {
					switch name {
					case "B-up":
						ms = 1660
					case "B-down":
						ms = 426
					case "C":
						speed = 5
						ms = 500
					case "D", "E", "F", "G":
						ms = 600
					}
				}
				if sec >= 40 && name != "D" && name != "C" {
					ms = 120
				}
				var rates [2]float64
				rates[d] = speed
				if name == "F" && sec >= 0 {
					rates[1] = .04
				}
				x := r.controllers[i][d].Applied
				l.bound[d] = x > 0
				if x > 0 {
					rates[d] = min(speed, x)
				}
				u := usage{Active: active, Effective: float64(active)}
				if name == "E" {
					u.LongIdle = 100
				}
				if name == "F" {
					u.Light = 1
					u.Effective += .2
				}
				l.traffic(now, rates[0], rates[1], u)
				if x == 0 {
					q.observe(now, rates[0], rates[1], active)
				}
				if sec%10 == 0 {
					q.record(now, "same", ms, true)
				}
				l.analyse(now, *q)
			}
			v := r.refresh(now, &b, online)
			b.update(now, online, [2]int64{4, 4})
			c := v.Channels[0][d]
			if sec >= 0 && (sec == 0 || sec == 20 || sec == 40 || sec == 60 || sec == 90 || sec == 120 || sec == 150) {
				trace += fmt.Sprintf(" %.2f/%.2f/%d/%.0f/%d", c.Capacity, c.Applied, b.share([2]int64{}), 100*c.Confidence, b.learners[0].State)
			}
			if (name == "A" || name == "E" || name == "F") && c.Applied != 0 {
				t.Fatal(name, c)
			}
			if sec == 20 && (name == "B-down" || name == "B-up" || name == "G" || name == "D") && c.Applied == 0 {
				t.Fatal(name, "missed", c)
			}
			if name == "D" && sec >= 40 && c.Applied != 0 {
				t.Fatal("ineffective intervention", c)
			}
			if sec == 150 && c.Applied != 0 {
				t.Fatal("not released", name, c)
			}
			if math.IsNaN(c.Capacity) || c.Applied > 0 && c.Applied < c.Capacity*.75 {
				t.Fatal(c)
			}
		}
		t.Log(name, trace)
	}
}
func TestPartialAndExpiredBaseline(t *testing.T) {
	var l learner
	var q quality
	n := time.Unix(10000, 0)
	for sec := range 1050 {
		now := n.Add(time.Duration(sec) * time.Second)
		rate := 30.
		if sec >= 60 && sec < 100 {
			rate = 0
		}
		l.traffic(now, rate, 0, usage{Active: 4})
		if sec%10 == 0 {
			q.record(now, "same", 120+rate, true)
		}
		l.analyse(now, q)
		if sec < 60 && l.Counts[0] != 0 {
			t.Fatal("loaded baseline")
		}
		if sec == 95 && l.Counts[0] != 3 {
			t.Fatal(l.Counts)
		}
	}
	if !l.BaselineExpired || l.State != unknown {
		t.Fatal(l.monitor)
	}
}
