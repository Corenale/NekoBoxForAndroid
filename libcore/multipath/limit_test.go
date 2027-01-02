package multipath

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"sync"
	"testing"
	"testing/synctest"
	"time"
)

func manual(s *Signals, rates ...float64) {
	var x [6]float64
	copy(x[:], rates)
	s.ConfigureLimiter(fmt.Sprintf(`{"Mode":1,"Directions":[true,true],"Rates":[%g,%g,%g,%g,%g,%g]}`, x[0], x[1], x[2], x[3], x[4], x[5]))
}
func tracked(t testing.TB, s *Signals, id int32) *lease {
	l := newLink(t.Context(), id, 1, &counters{})
	l.signals = s
	o, e := l.track(&mockSocket{p: &mockProxy{}}, true)
	if e != nil {
		t.Fatal(e)
	}
	return o
}
func TestRecoverySwitchesSide(t *testing.T) {
	b := scheduler{options: 15}
	b.configure(settingsBalance{adaptive, 1, 50, 30, 10})
	n := time.Now()
	b.update(n, online, [2]int64{})
	for j := range 12 {
		i := int32(j % 2)
		available := online
		available[i] = false
		b.update(n, available, [2]int64{})
		b.reset(i, int64(j+2))
		b.update(n, online, [2]int64{})
		if b.weight != 10+int(i)*80 {
			t.Fatal(j, b.weight, b.ramp)
		}
		n = n.Add(time.Second)
	}
	b.update(n, [2]bool{}, [2]int64{})
	b.update(n, [2]bool{true, false}, [2]int64{})
	b.update(n, online, [2]int64{})
	if b.ramp != 0 || b.returning != 0 || b.share([2]int64{}) != 50 {
		t.Fatal("stale priority")
	}
	for _, st := range []int{adaptive, roundRobin, weighted} {
		b.update(n, [2]bool{false, true}, [2]int64{})
		b.configure(settingsBalance{st, 2, 30, 30, 10})
		if b.ramp != 0 || b.returning != 0 {
			t.Fatal(st)
		}
	}
}
func TestLightActivity(t *testing.T) {
	for _, udp := range []bool{false, true} {
		c := tracked(t, NewSignals(0, 0), 0)
		c.udp.Store(udp)
		n := time.Now()
		for i := range 20 {
			c.bytes.Add(120)
			u := c.l.sampleUsage(n.Add(time.Duration(i) * time.Second))
			if u.Active > 0 || i >= 2 && u.Light != 1 {
				t.Fatal(i, u)
			}
		}
		for i := range 100 {
			if i%15 == 0 {
				c.bytes.Add(50)
			}
			u := c.l.sampleUsage(n.Add(time.Duration(20+i) * time.Second))
			if i >= 5 && (u.Light > 0 || u.Active > 0) {
				t.Fatal(u)
			}
		}
	}
}
func TestManualShared(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		s := NewSignals(0, 0)
		c := tracked(t, s, 0)
		if c.limited(0) || c.limited(1) {
			t.Fatal("off")
		}
		manual(s, 0, 1, 0, 2, 0, .5)
		var wg sync.WaitGroup
		start := time.Now()
		for i := range 10 {
			owner := tracked(t, s, int32(i%2))
			if owner.limited(0) || !owner.limited(1) {
				t.Fatal("direction")
			}
			wg.Go(func() {
				if e := owner.paceBytes(1, 12500); e != nil {
					t.Error(e)
				}
			})
		}
		wg.Wait()
		if elapsed := time.Since(start); elapsed < time.Second || elapsed > 2*time.Second {
			t.Fatal(elapsed)
		}
		t.Log("10 uploads elapsed", time.Since(start), "peak", s.limiter.peak)
		manual(s, 0, 0, .8, 0, 0, 0)
		start = time.Now()
		if e := c.paceBytes(0, 10000); e != nil || time.Since(start) != 100*time.Millisecond || c.limited(1) {
			t.Fatal(e, time.Since(start))
		}
		if tracked(t, s, 1).limited(0) {
			t.Fatal("wrong side")
		}
		p, _ := c.l.track(&mockSocket{p: &mockProxy{}}, false)
		if p.limited(0) {
			t.Fatal("physical transport")
		}
	})
}
func TestPacingInterrupts(t *testing.T) {
	for _, op := range []string{"disable", "deadline", "close", "cancel", "shutdown", "update", "generation"} {
		t.Run(op, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				s := NewSignals(0, 0)
				manual(s, 0, .01)
				c := tracked(t, s, 0)
				done := make(chan error, 1)
				go func() { done <- c.paceBytes(1, 20000) }()
				synctest.Wait()
				if s.limiter.waiting != 1 {
					t.Fatal("did not wait")
				}
				var want error
				switch op {
				case "disable":
					s.ConfigureLimiter("{}")
				case "deadline":
					c.interrupt(1, time.Now().Add(5*time.Millisecond))
					want = os.ErrDeadlineExceeded
				case "close":
					c.Close()
					want = net.ErrClosed
				case "cancel":
					c.l.cancel()
					want = context.Canceled
				case "shutdown":
					s.Stop()
					want = net.ErrClosed
				case "update":
					manual(s, 0, 100)
				case "generation":
					c.l.platform = &fakePlatform{}
					s.ConfigureLimiter("{}")
					want = unavailable
				}
				select {
				case e := <-done:
					if !errors.Is(e, want) {
						t.Fatal(e, want)
					}
				case <-time.After(50 * time.Millisecond):
					t.Fatal("did not wake")
				}
				if s.limiter.waiting != 0 {
					t.Fatal("retained")
				}
			})
		})
	}
}
func TestLimitBounded(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		s := NewSignals(0, 0)
		manual(s, 0, .001)
		var wg sync.WaitGroup
		for range pendingLimit {
			c := tracked(t, s, 0)
			wg.Go(func() { _ = c.paceBytes(1, 5000) })
		}
		synctest.Wait()
		if e := tracked(t, s, 0).paceBytes(1, 500); e != queueFull {
			t.Fatal(e)
		}
		s.Stop()
		wg.Wait()
		if s.limiter.waiting != 0 || s.limiter.peak != pendingLimit {
			t.Fatal("queue")
		}
	})
}

type shortConn struct{ net.Conn }

func (shortConn) Write([]byte) (int, error) { return 5, io.ErrClosedPipe }
func TestPartialLimitedWrite(t *testing.T) {
	s := NewSignals(0, 0)
	manual(s, 0, 100)
	c := stream{shortConn{}, tracked(t, s, 0)}
	if n, e := c.Write(make([]byte, 100)); n != 5 || e != io.ErrClosedPipe || c.owner.bytes.Load() != 5 {
		t.Fatal(n, e)
	}
}
func TestRealPacing(t *testing.T) {
	listener, e := net.Listen("tcp4", "127.0.0.1:0")
	if e != nil {
		t.Fatal(e)
	}
	defer listener.Close()
	a, e := net.Dial("tcp4", listener.Addr().String())
	if e != nil {
		t.Fatal(e)
	}
	defer a.Close()
	b, e := listener.Accept()
	if e != nil {
		t.Fatal(e)
	}
	defer b.Close()
	s := NewSignals(0, 0)
	c := stream{a, tracked(t, s, 0)}
	c.SetDeadline(time.Now().Add(4 * time.Second))
	b.SetDeadline(time.Now().Add(4 * time.Second))
	buf := make([]byte, 40000)
	manual(s, 0, 2)
	start := time.Now()
	if n, e := c.Write(buf); e != nil || n != len(buf) {
		t.Fatal(e, n)
	}
	if _, e = io.ReadFull(b, buf); e != nil {
		t.Fatal(e)
	}
	t.Log("TCP upload", time.Since(start))
	if time.Since(start) < 150*time.Millisecond {
		t.Fatal("TCP upload bypass")
	}
	manual(s, 2, 0)
	if _, e = b.Write(buf); e != nil {
		t.Fatal(e)
	}
	start = time.Now()
	if _, e = io.ReadFull(&c, buf); e != nil || time.Since(start) < 125*time.Millisecond {
		t.Fatal("TCP download", e)
	}
	t.Log("TCP download", time.Since(start))
	pc, e := net.ListenPacket("udp4", "127.0.0.1:0")
	if e != nil {
		t.Fatal(e)
	}
	defer pc.Close()
	u := packets{pc, tracked(t, s, 1)}
	u.SetDeadline(time.Now().Add(3 * time.Second))
	manual(s, 2, 2)
	start = time.Now()
	if n, e := u.WriteTo(buf, pc.LocalAddr()); e != nil || n != len(buf) {
		t.Fatal(e, n)
	}
	if n, _, e := u.ReadFrom(buf); e != nil || n != len(buf) || time.Since(start) < 260*time.Millisecond {
		t.Fatal(e, n, time.Since(start))
	}
	t.Log("UDP roundtrip", time.Since(start))
}
func attach311(l *link) { l.signals = NewSignals(0, 0) }
func BenchmarkPacing(b *testing.B) {
	for _, mode := range []string{"Off", "Manual", "Adaptive"} {
		b.Run(mode, func(b *testing.B) {
			s := NewSignals(0, 0)
			c := tracked(b, s, 0)
			if mode == "Manual" {
				manual(s, 0, 100000)
			}
			if mode == "Adaptive" {
				s.ConfigureLimiter(`{"Mode":2,"Directions":[false,true]}`)
				s.limiter.apply(time.Now(), [6]float64{3: 100000})
			}
			b.ReportAllocs()
			for b.Loop() {
				if c.limited(1) {
					c.paceBytes(1, 256)
				}
			}
		})
	}
}

func TestPaceConcurrentReconfigure(t *testing.T) {
	s := NewSignals(0, 0)
	c := tracked(t, s, 0)
	var wg sync.WaitGroup
	for range 10 {
		wg.Go(func() {
			for range 100 {
				if c.limited(1) {
					if e := c.paceBytes(1, 32); e != nil {
						t.Error(e)
					}
				}
			}
		})
	}
	for i := range 200 {
		manual(s, 0, float64(i%5), 0, 10)
		c.interrupt(1, time.Time{})
		if i%7 == 0 {
			s.ConfigureLimiter("{}")
		}
	}
	wg.Wait()
	if s.limiter.peak > 10 || len(s.limiter.spare) > pendingLimit {
		t.Fatal("unbounded waits")
	}
}
