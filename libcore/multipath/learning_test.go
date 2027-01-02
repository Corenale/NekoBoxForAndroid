package multipath

import (
	"context"
	"errors"
	"fmt"
	"net"
	"os"
	"runtime"
	"testing"
	"time"
)

func TestActivityAndBlockedServer(t *testing.T) {
	g, _ := fixture(t)
	l := g.ready[0]
	now := time.Now()
	var leases []*lease
	for range 100 {
		c, _ := l.track(&mockSocket{p: &mockProxy{}}, true)
		leases = append(leases, c)
	}
	for i, c := range leases {
		if i < 2 {
			c.bytes.Add(8192)
		} else {
			c.bytes.Add(48)
		}
	}
	u := l.sampleUsage(now)
	if u.Active != 2 || u.Idle != 98 || u.Effective > 2.5 {
		t.Fatal(u)
	}
	for _, c := range leases {
		c.bytes.Add(50)
	}
	u = l.sampleUsage(now.Add(70 * time.Second))
	if u.LongIdle != 100 || u.Effective != 0 {
		t.Fatal(u)
	}
	left, right := net.Pipe()
	defer right.Close()
	owner, _ := l.track(left, true)
	conn := &stream{left, owner}
	done := make(chan error, 1)
	go func() { _, e := conn.Write([]byte("blocked")); done <- e }()
	for owner.writers.Load() == 0 {
		runtime.Gosched()
	}
	l.sampleUsage(now)
	if l.sampleUsage(now.Add(61*time.Second)).Stalled != 1 {
		t.Fatal("stalled write")
	}
	l.stop()
	select {
	case e := <-done:
		if e == nil {
			t.Fatal("unexpected progress")
		}
	case <-time.After(time.Second):
		t.Fatal("blocked")
	}
	if l.stats.leases.Load() != 0 || l.stats.active.Load() != 0 {
		t.Fatal("retained")
	}
}
func TestGenerationStress(t *testing.T) {
	for i := range 2000 {
		ctx, cancel := context.WithCancel(t.Context())
		var c counters
		l := newLink(ctx, int32(i%2), int64(i+1), &c)
		a, b := net.Pipe()
		o, _ := l.track(a, true)
		l.track(b, false)
		cancel()
		l.stop()
		o.Close()
		l.stop()
		if c.closed.Load() != 2 || c.leases.Load() != 0 || c.active.Load() != 0 {
			t.Fatal(i)
		}
	}
}
func TestLearningWindows(t *testing.T) {
	var l learner
	var q quality
	n := time.Unix(100000, 0)
	step := func(d, u, ms float64) {
		for range 5 {
			n = n.Add(time.Second)
			l.traffic(n, d, u, usage{Active: 4})
		}
		q.record(n, "same", ms, true)
		l.analyse(n, q)
	}
	for range 5 {
		step(0, 0, 150)
	}
	if l.State != normal || l.Rates[0].Count != 0 {
		t.Fatal(l.monitor)
	}
	step(30, 0, 1000)
	if l.State != elevated {
		t.Fatal(l.State)
	}
	step(30, 0, 150)
	if l.State != normal {
		t.Fatal(l.State)
	}
	for range 4 {
		step(5, 0, 700)
	}
	if l.State != severe || l.Category < 3 || l.Direction != download {
		t.Fatal(l.monitor)
	}
	for range 4 {
		step(0, 6, 160)
	}
	if l.State != normal || l.Direction != upload || l.Counts[upload] != 4 {
		t.Fatal(l.monitor)
	}
	for range 5 {
		step(4, 6, 400)
	}
	if l.Direction != mixed || l.Counts[mixed] != 5 {
		t.Fatal(l.monitor)
	}
	l.analyse(n.Add(16*time.Minute), q)
	if l.State != unknown || l.Counts[0] != 0 {
		t.Fatal("expired baseline")
	}
	q.record(n.Add(20*time.Minute), "other", 100, true)
	l.analyse(n.Add(20*time.Minute), q)
	if l.Counts[0] != 0 || l.Rates[0].Count != 0 {
		t.Fatal("different host")
	}
}
func TestSimulateSmart(t *testing.T) {
	for _, name := range []string{"A", "B", "C", "D", "E", "F", "G", "H", "I", "J"} {
		for preset := range 3 {
			b := scheduler{options: 15}
			b.configure(settingsBalance{adaptive, preset, 50, 30, 10})
			start := time.Unix(100000, 0)
			result := ""
			live := online
			begin := -120
			if name == "D" {
				begin = -1800
			}
			for sec := begin; sec <= 180; sec++ {
				now := start.Add(time.Duration(sec) * time.Second)
				rate := [2][2]float64{{30, 0}, {60, 0}}
				delay := [2]float64{150, 150}
				users := [2]int64{5, 5}
				if sec < -60 || name == "D" && sec < 0 {
					rate = [2][2]float64{}
				}
				if sec >= 0 {
					switch name {
					case "B":
						if sec < 90 {
							f := min(1., float64(sec)/40)
							rate[1][0] = 60 - 55*f
							delay[1] = 150 + 550*f
						}
					case "C":
						rate = [2][2]float64{{30, 0}, {20, 0}}
						if sec >= 60 {
							rate = [2][2]float64{{0, 3}, {0, 15}}
						}
					case "D":

						if sec < 30 {
							rate = [2][2]float64{}
						}
					case "E":
						if sec == 10 {
							delay[1] = 1000
						}
					case "F":
						live[1] = sec < 10 || sec >= 30
						if sec == 30 {
							b.reset(1, 2)
						}
					case "G":
						if sec < 40 {
							delay[1] = 700
							rate[1][0] = 5
						} else if sec < 120 {
							users[1] = 1
							rate[1][0] = .05
						}
					case "H":
						if sec >= 10 && sec < 90 {
							delay = [2]float64{700, 700}
						}
					case "I":
						users[1] = 2
					case "J":
						users = [2]int64{0, 1}
						rate = [2][2]float64{{.001, 0}, {50, 0}}
					}
				}
				for i := range 2 {
					if !live[i] {
						continue
					}
					u := usage{Active: users[i], Effective: float64(users[i])}
					if i == 1 && name == "I" && sec >= 0 {
						u.Idle = 98
						u.Effective += .5
					}
					b.learners[i].traffic(now, rate[i][0], rate[i][1], u)
					b.q[i].observe(now, rate[i][0], rate[i][1], users[i])
					if sec%10 == 0 && (name != "D" || sec >= 30 || sec%60 == 0) {
						b.q[i].record(now, "same", delay[i], true)
					}
					b.learners[i].analyse(now, b.q[i])
				}
				b.update(now, live, users)
				if sec >= 0 && sec%10 == 0 {
					w := b.share(users)
					if !live[1] {
						w = 100
					}
					if w < 10 || w > 90 && live[1] {
						t.Fatal(name, sec, w)
					}
					if name == "F" && sec == 30 && w != 90 {
						t.Fatal("rejoin", w)
					}
					if name == "G" && sec == 70 && b.learners[1].State != normal {
						t.Fatal("light traffic should permit recovery")
					}
					if name == "H" && sec >= 10 && sec <= 90 && b.penalty(0) != b.penalty(1) {
						t.Fatal("common degradation")
					}
					if name == "F" && !live[1] {
						result += " 100/-/-"
						continue
					}
					if name == "E" && b.learners[1].State >= congested {
						t.Fatal("spike")
					}
					result += fmt.Sprintf(" %d/%d/%d", w, int(b.learners[1].Rates[map[bool]int{true: 1}[name == "C" && sec >= 60]].Confidence*100), b.learners[1].State)
				}
			}
			t.Logf("%s %d%s", name, preset, result)
		}
	}
}
func BenchmarkLearn(b *testing.B) {
	var l learner
	var q quality
	n := time.Now()
	b.ReportAllocs()
	for b.Loop() {
		n = n.Add(time.Second)
		l.traffic(n, 30, 0, usage{Active: 3})
		l.analyse(n, q)
	}
}

func TestSmartLimitsAndLegacy(t *testing.T) {
	n := time.Unix(100000, 0)
	s := synthetic(1, n, [3]float64{30, 150, 0}, [3]float64{30, 150, 0})
	s.options = 15
	s.cfg.Minimum = 24
	s.learners[1].State = severe
	s.learners[1].lastProbe = n
	s.update(n.Add(25*time.Second), online, [2]int64{})
	if s.weight != 75 || s.decision.Limit != 25 || !s.decision.FloorApplied {
		t.Fatal(s.decision, s.weight)
	}
	s.update(n.Add(30*time.Second), online, [2]int64{})
	if s.decision.Limit != 10 || s.weight > 76 {
		t.Fatal("repeated acceleration")
	}
	s.learners[1].State = recovering
	s.update(n.Add(35*time.Second), online, [2]int64{})
	if s.weight != 70 || !s.decision.Recovery {
		t.Fatal("recovery", s.weight)
	}
	for _, strategy := range []int{roundRobin, weighted, least, latency, adaptive} {
		s.configure(settingsBalance{strategy, 1, 32, 30, 10})
		original := s
		original.options = 0
		if strategy == adaptive {
			s.options = 14
		}
		for i := range 100 {
			load := [2]int64{int64(i % 4), 2}
			now := n.Add(time.Duration(i) * time.Second)
			s.update(now, online, load)
			original.update(now, online, load)
			if s.choose(i%2, load) != original.choose(i%2, load) {
				t.Fatal(strategy)
			}
		}
	}
}
func TestIdleProbeBudget(t *testing.T) {
	g, _ := fixture(t)
	g.signals = NewSignals(0, 0)
	g.signals.ConfigureSmart(15, 0)
	g.signals.ConfigureBalance(adaptive, 1, 50, 10, 10)
	n := time.Now()
	g.refreshBalance(n.Add(-time.Second))
	g.stats[0].up.Add(64)
	g.refreshBalance(n)
	due := func() bool { return g.extraDue(g.ready[0], n.Add(-time.Minute), n.Add(time.Minute)) }
	if due() {
		t.Fatal("keepalive")
	}
	g.stats[0].up.Add(10000)
	g.refreshBalance(n.Add(time.Second))
	if !due() {
		t.Fatal("active")
	}
	g.ready[1] = nil
	if due() {
		t.Fatal("standby")
	}
}
func BenchmarkSmartRecalculate(b *testing.B) {
	now := time.Now()
	s := synthetic(1, now, [3]float64{30, 60, 8}, [3]float64{60, 40, 5})
	s.options = 15
	for i := range 2 {
		s.learners[i].Rates[0] = directionRate{Recent: 30, Typical: 35, Confidence: .9, Count: 20}
	}
	b.ReportAllocs()
	for b.Loop() {
		s.last = time.Time{}
		s.update(now, online, [2]int64{4, 5})
	}
}

func TestLoopbackBlockedRead(t *testing.T) {
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	for i := range 100 {
		socket, e := net.DialTimeout("tcp4", listener.Addr().String(), time.Second)
		if e != nil {
			t.Fatal(e)
		}
		peer, e := listener.Accept()
		if e != nil {
			socket.Close()
			t.Fatal(e)
		}
		var stats counters
		l := newLink(t.Context(), 0, int64(i+1), &stats)
		owner, _ := l.track(socket, true)
		c := stream{socket, owner}
		if e = c.SetReadDeadline(time.Now().Add(2 * time.Millisecond)); e != nil {
			t.Fatal(e)
		}
		var buf [1]byte
		if _, e = c.Read(buf[:]); !errors.Is(e, os.ErrDeadlineExceeded) {
			t.Fatal(e)
		}
		c.SetReadDeadline(time.Time{})
		result := make(chan error, 1)
		go func() { _, readErr := c.Read(buf[:]); result <- readErr }()
		l.stop()
		peer.Close()
		select {
		case err := <-result:
			if err == nil {
				t.Fatal("successful read")
			}
		case <-time.After(time.Second):
			t.Fatal("retired read stuck")
		}
		if stats.leases.Load() != 0 {
			t.Fatal("leak")
		}
	}
}

func TestSmartThreeDays(t *testing.T) {
	var b scheduler
	b.options = 15
	b.configure(settingsBalance{adaptive, 1, 50, 30, 17})
	now := time.Unix(100000, 0)
	for sec := range 72 * 3600 {
		now = now.Add(time.Second)
		for i := range 2 {
			if sec%3600 == 0 {
				b.reset(int32(i), int64(sec+1))
			}
			if sec%60 == 0 {
				b.q[i].record(now, "same", 420, true)
			}
			var u usage
			if sec%3600 > 3300 {
				u = usage{Active: 3, Effective: 3}
			}
			b.learners[i].traffic(now, float64(u.Active)*10, 0, u)
			b.learners[i].analyse(now, b.q[i])
			if b.learners[i].State > normal {
				t.Fatal("high baseline", sec)
			}
		}
		b.update(now, online, [2]int64{})
		if b.share([2]int64{}) != 50 {
			t.Fatal(sec)
		}
	}
	if b.learners[0].Rates[0].Confidence != 1 {
		t.Fatal("confidence")
	}
}
