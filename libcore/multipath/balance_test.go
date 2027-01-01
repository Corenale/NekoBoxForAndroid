package multipath

import (
	"context"
	"errors"
	"math"
	"net"
	"sync"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
)

func TestSmoothDistribution(t *testing.T) {
	for _, share := range []int{1, 30, 50, 70, 99} {
		g, p := fixture(t)
		g.balance.configure(settingsBalance{weighted, 1, share, 30, 10})
		n := 0
		for i := 1; i <= 10000; i++ {
			l, e := g.pick()
			if e != nil {
				t.Fatal(e)
			}
			if l.id == 0 {
				n++
			}
			if math.Abs(float64(n)-float64(i*share)/100) > .501 {
				t.Fatalf("burst at %d for %d", i, share)
			}
		}
		if n != share*100 {
			t.Fatal(n)
		}
		for _, id := range []int32{0, 1} {
			p.generation[id].Store(0)
			for range 20 {
				if l, e := g.pick(); e != nil || l.id == id {
					t.Fatal("disabled channel")
				}
			}
			p.generation[id].Store(1)
		}
	}
}
func TestLeastBurst(t *testing.T) {
	g, _ := fixture(t)
	g.balance.cfg.Strategy = least
	entered := make(chan struct{}, 100)
	release := make(chan struct{})
	var wg sync.WaitGroup
	for range 100 {
		wg.Go(func() {
			_, _, err := openSession(g, t.Context(), func(context.Context, adapter.Outbound) (net.Conn, error) {
				entered <- struct{}{}
				<-release
				return nil, errors.New("application server refused")
			})
			if err == nil {
				t.Error("unexpected dial")
			}
		})
	}
	for range 100 {
		<-entered
	}
	g.mu.Lock()
	loads := g.loads()
	g.mu.Unlock()
	close(release)
	wg.Wait()
	if loads != [2]int64{50, 50} || g.loads() != [2]int64{} || g.balance.q[0].Failure+g.balance.q[1].Failure != 0 {
		t.Fatal(loads)
	}
}

var online = [2]bool{true, true}

func synthetic(preset int, now time.Time, wifi, mobile [3]float64) scheduler {
	b := scheduler{}
	b.configure(settingsBalance{adaptive, preset, 50, 30, 10})
	for i, m := range [2][3]float64{wifi, mobile} {
		q := &b.q[i]
		q.record(now, "same", m[1], true)
		q.record(now, "same", m[1], true)
		q.Jitter = m[2]
		for range 5 {
			q.observe(now, m[0], 0, 4)
		}
	}
	for n := range 5 {
		b.update(now.Add(time.Duration(n)*5*time.Second), online, [2]int64{4, 4})
	}
	return b
}
func TestSimulations(t *testing.T) {
	start := time.Unix(10000, 0)
	equal := [3]float64{30, 60, 8}
	for preset := range 3 {
		a := synthetic(preset, start, equal, [3]float64{60, 40, 5})
		b := synthetic(preset, start, [3]float64{30, 30, 3}, [3]float64{80, 150, 40})
		c := synthetic(preset, start, equal, equal)
		if c.weight != 50 || a.weight >= 50 {
			t.Fatal("baseline")
		}
		weights := []int{c.weight}
		for n := 1; n <= 4; n++ {
			now := start.Add(time.Duration(20+5*n) * time.Second)
			c.q[0].record(now, "same", 60+float64(40*n), true)
			c.q[1].record(now, "same", 60, true)
			c.update(now, online, [2]int64{})
			weights = append(weights, c.weight)
		}
		c.q[0].record(start.Add(45*time.Second), "same", 0, false)
		c.update(start.Add(45*time.Second), [2]bool{false, true}, [2]int64{})
		weights = append(weights, 0)
		for n := range 12 {
			now := start.Add(time.Duration(50+5*n) * time.Second)
			for i := range 2 {
				c.q[i].record(now, "same", 60, true)
			}
			c.update(now, online, [2]int64{})
			weights = append(weights, c.weight)
			if c.weight < 10 || c.weight > 90 || absInt(c.weight-weights[len(weights)-2]) > 10 {
				t.Fatal(weights)
			}
		}
		d := synthetic(preset, start, [3]float64{0, 60, 8}, [3]float64{0, 60, 8})
		e := d
		for range 10 {
			e.q[0].observe(start.Add(25*time.Second), 100, 0, 1)
		}
		e.update(start.Add(25*time.Second), online, [2]int64{1, 0})
		if d.weight != 50 || e.weight != 50 || e.q[0].Samples != 0 {
			t.Fatal("idle bias")
		}
		t.Logf("preset %d Wi-Fi %%: A %d B %d C %v D %d E %d", preset, a.weight, b.weight, weights, d.weight, e.weight)
	}
}
func absInt(x int) int {
	if x < 0 {
		return -x
	}
	return x
}
func TestLatencyFreshnessAndGeneration(t *testing.T) {
	now := time.Unix(1000, 0)
	b := synthetic(1, now, [3]float64{0, 40, 3}, [3]float64{0, 80, 3})
	b.cfg.Strategy = latency
	if b.share([2]int64{}) != 100 {
		t.Fatal("expected wifi")
	}
	b.q[1].Mean = 41
	b.update(now.Add(30*time.Second), online, [2]int64{})
	if b.share([2]int64{}) != 50 {
		t.Fatal("tie")
	}
	b.q[0].Jitter = 60
	b.update(now.Add(40*time.Second), online, [2]int64{})
	if b.share([2]int64{}) != 0 {
		t.Fatal("high jitter")
	}
	b.update(now.Add(150*time.Second), online, [2]int64{})
	if b.valid || b.fast != 0 {
		t.Fatal("stale")
	}
	b.reset(1, 3)
	if b.q[1].Count != 0 || b.valid || b.q[1].Generation != 3 {
		t.Fatal("profile replaced")
	}
	if fraction(0, 0) != .5 {
		t.Fatal("zero")
	}
}
func TestConcurrentSnapshotAndPolicy(t *testing.T) {
	g, p := fixture(t)
	s := NewSignals(0, 0)
	g.signals = s
	var wg sync.WaitGroup
	wg.Go(func() {
		for n := range 500 {
			s.ConfigureBalance(int32(n%5), 1, 30, 30, 10)
			g.refreshBalance(time.Now())
		}
	})
	wg.Go(func() {
		for range 500 {
			_, _ = g.pick()
			_ = s.BalanceSnapshot()
		}
	})
	wg.Wait()
	for _, pref := range []int32{0, 1} {
		g.platform = policyPlatform{p, pref, ""}
		for strategy := range 5 {
			s.ConfigureBalance(int32(strategy), 1, 30, 30, 10)
			g.refreshBalance(time.Now())
			if l, e := g.pick(); e != nil || l.id != pref {
				t.Fatal("standby")
			}
			v := s.view.Load()
			if v.Channels[pref].Weight != 100 || v.Channels[1-pref].Weight != 0 {
				t.Fatal(v)
			}
		}
	}
	s.Stop()
	if _, e := g.pick(); e != context.Canceled {
		t.Fatal(e)
	}
}

func benchmarkSelect(b *testing.B, strategy int) {
	p := &fakePlatform{}
	g := &group{platform: p, signals: NewSignals(0, 0)}
	for i := range 2 {
		p.generation[i].Store(1)
		g.ready[i] = newLink(b.Context(), int32(i), 1, &g.stats[i])
	}
	g.balance.configure(settingsBalance{strategy, 1, 30, 30, 10})
	g.balance.valid = true
	g.balance.weight = 35
	b.ReportAllocs()
	for b.Loop() {
		_, _ = g.pick()
	}
}
func BenchmarkRoundRobin(b *testing.B) { benchmarkSelect(b, roundRobin) }
func BenchmarkWeighted(b *testing.B)   { benchmarkSelect(b, weighted) }
func BenchmarkAdaptive(b *testing.B)   { benchmarkSelect(b, adaptive) }
func BenchmarkMetrics(b *testing.B) {
	var q quality
	now := time.Now()
	b.ReportAllocs()
	for b.Loop() {
		q.observe(now, 40, 2, 3)
		q.record(now, "same", 40, true)
	}
}
func BenchmarkRecalculate(b *testing.B) {
	now := time.Now()
	s := synthetic(1, now, [3]float64{30, 60, 8}, [3]float64{60, 40, 5})
	b.ReportAllocs()
	for b.Loop() {
		s.last = time.Time{}
		s.update(now, online, [2]int64{})
	}
}
