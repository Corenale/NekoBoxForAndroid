package multipath

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net"
	"os"
	"strings"
	"sync"
	"testing"
	"testing/synctest"
	"time"
)

type pausedWriter struct {
	net.Conn
	bytes.Buffer
	first, resume chan struct{}
}

func (w *pausedWriter) Read(p []byte) (int, error) { return w.Conn.Read(p) }
func (w *pausedWriter) Write(p []byte) (int, error) {
	first := w.Len() == 0
	n, e := w.Buffer.Write(p)
	if first {
		close(w.first)
		<-w.resume
	}
	return n, e
}

func TestWriteOrderAcrossDisable(t *testing.T) {
	for _, mode := range []string{"off", "manual", "adaptive"} {
		t.Run(mode, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				s := NewSignals(0, 0)
				manual(s, 0, 1)
				w := &pausedWriter{first: make(chan struct{}), resume: make(chan struct{})}
				c := stream{w, tracked(t, s, 0)}
				a := bytes.Repeat([]byte("A"), 32000)
				b := []byte("BBB")
				done := make(chan struct{}, 2)
				send := func(p []byte) {
					if n, e := c.Write(p); e != nil || n != len(p) {
						t.Errorf("wrote %d: %v", n, e)
					}
					done <- struct{}{}
				}
				go send(a)
				<-w.first
				if w.Len() >= len(a) {
					t.Fatal("expected split write")
				}
				switch mode {
				case "off":
					s.ConfigureLimiter("{}")
				case "manual":
					manual(s, 0, 5)
				case "adaptive":
					s.ConfigureLimiter(`{"Mode":2,"Directions":[false,true]}`)
				}
				go send(b)
				synctest.Wait()
				close(w.resume)
				<-done
				<-done
				if !bytes.Equal(w.Bytes(), append(a, b...)) {
					t.Fatalf("B at offset %d, want %d", bytes.Index(w.Bytes(), b), len(a))
				}
			})
		})
	}
}

type delivered struct {
	net.Conn
	err error
}

func (d delivered) Read(p []byte) (int, error) { return copy(p, "tcp"), d.err }
func (d delivered) ReadFrom(p []byte) (int, net.Addr, error) {
	return copy(p, "udp"), &net.UDPAddr{Port: 123}, d.err
}
func (d delivered) WriteTo(p []byte, _ net.Addr) (int, error) { return len(p), nil }

func TestConsumedDataOnPacingFailure(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		s := NewSignals(0, 0)
		manual(s, .001)
		c := tracked(t, s, 0)
		c.interrupt(0, time.Now().Add(time.Millisecond))
		p := make([]byte, 10)
		udp := packets{delivered{}, c}
		n, a, err := udp.ReadFrom(p)
		if !errors.Is(err, os.ErrDeadlineExceeded) || n != 3 || a == nil || a.(*net.UDPAddr).Port != 123 || string(p[:n]) != "udp" {
			t.Fatal(n, a, err)
		}
		tcp := stream{delivered{}, c}
		n, err = tcp.Read(p)
		if !errors.Is(err, os.ErrDeadlineExceeded) || n != 3 || string(p[:n]) != "tcp" {
			t.Fatal(n, err)
		}
		c.l.cancel()
		if n, e := tcp.Read(p); n != 3 || !errors.Is(e, context.Canceled) {
			t.Fatal(n, e)
		}
		tcp.Conn = delivered{err: io.EOF}
		if n, e := tcp.Read(p); n != 3 || e != io.EOF {
			t.Fatal(n, e)
		}
		if c.bytes.Load() != 12 || c.l.stats.down.Load() != 12 {
			t.Fatal("incorrect receive accounting")
		}
	})
}

func TestCreditAndDisable(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		s := NewSignals(0, 0)
		manual(s, 0, 2)
		time.Sleep(20 * time.Millisecond)
		manual(s, 0, 1)
		if got := s.limiter.buckets[1].tokens; got != 3125 {
			t.Fatal(got)
		}
		manual(s, 0, 3)
		if got := s.limiter.buckets[1].tokens; got != 3125 {
			t.Fatal(got)
		}
		b := scheduler{options: 15}
		v := s.limiter.refresh(time.Now(), &b, online)
		s.view.Store(&balanceView{Limiter: v})
		if !b.learners[0].bound[1] {
			t.Fatal("not bound")
		}
		var wg sync.WaitGroup
		for i := range 32 {
			c := tracked(t, s, int32(i%2))
			wg.Go(func() {
				if err := c.paceBytes(1, 50000); err != nil {
					t.Error(err)
				}
			})
		}
		synctest.Wait()
		if s.limiter.waiting != 32 {
			t.Fatal(s.limiter.waiting)
		}
		now := time.Now()
		s.ConfigureLimiter("{}")
		wg.Wait()
		if time.Now() != now || s.limiter.waiting != 0 || len(s.limiter.queue[1]) != 0 || s.limiter.buckets[1].tokens != 0 {
			t.Fatal("disable")
		}
		if strings.Contains(s.BalanceSnapshot(), "Limiter") {
			t.Fatal("stale snapshot")
		}
		s.limiter.refresh(now, &b, online)
		for _, l := range b.learners {
			if l.bound != [2]bool{} {
				t.Fatal("stale bound")
			}
		}
	})
}

func TestNoBargingUnderSharedLimit(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		s := NewSignals(0, 0)
		manual(s, 0, .8)
		big := tracked(t, s, 0)
		start := time.Now()
		done := make(chan error, 1)
		go func() { done <- big.paceBytes(1, 2500) }()
		synctest.Wait()
		// New small requests could previously drain the bucket every ms.
		var wg sync.WaitGroup
		for i := range 24 {
			small := tracked(t, s, int32(i%2))
			wg.Go(func() {
				for range 10 {
					if err := small.paceBytes(1, 100); err != nil {
						t.Error(err)
						return
					}
				}
			})
		}
		select {
		case e := <-done:
			if e != nil || time.Since(start) != 25*time.Millisecond {
				t.Fatal(e, time.Since(start))
			}
		case <-time.After(26 * time.Millisecond):
			t.Fatal("older request starved")
		}
		wg.Wait()
		if s.limiter.waiting != 0 {
			t.Fatal("retained waiters")
		}
	})
}

func TestPrivateSlowBucketDoesNotBlockPeer(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		s := NewSignals(0, 0)
		manual(s, 0, 1, 0, .001)
		slow, fast := tracked(t, s, 0), tracked(t, s, 1)
		done := make(chan error, 1)
		go func() { done <- slow.paceBytes(1, 1024) }()
		synctest.Wait()
		start := time.Now()
		if err := fast.paceBytes(1, 1250); err != nil || time.Since(start) != 10*time.Millisecond {
			t.Fatal(err, time.Since(start))
		}
		slow.Close()
		if !errors.Is(<-done, net.ErrClosed) {
			t.Fatal("close")
		}
	})
}

func TestSplitWriteInterruptedAfterPrefix(t *testing.T) {
	for _, op := range []string{"deadline", "close", "cancel", "stop"} {
		t.Run(op, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				s := NewSignals(0, 0)
				manual(s, 0, 1)
				w := &pausedWriter{first: make(chan struct{}), resume: make(chan struct{})}
				c := stream{w, tracked(t, s, 0)}
				p := bytes.Repeat([]byte("x"), 32000)
				var n int
				var err error
				done := make(chan struct{})
				go func() { n, err = c.Write(p); close(done) }()
				<-w.first
				prefix := w.Len()
				close(w.resume)
				synctest.Wait()
				if s.limiter.waiting != 1 {
					t.Fatal("expected pacing between chunks")
				}
				var want error
				switch op {
				case "deadline":
					c.owner.interrupt(1, time.Now())
					want = os.ErrDeadlineExceeded
				case "close":
					c.Close()
					want = net.ErrClosed
				case "cancel":
					c.owner.l.cancel()
					want = context.Canceled
				case "stop":
					s.Stop()
					want = net.ErrClosed
				}
				<-done
				if !errors.Is(err, want) || n != prefix || !bytes.Equal(w.Bytes(), p[:prefix]) || c.owner.bytes.Load() != int64(prefix) {
					t.Fatalf("written %d, returned %d, error %v", w.Len(), n, err)
				}
			})
		})
	}
}
