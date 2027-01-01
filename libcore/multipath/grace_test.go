package multipath

import (
	"context"
	"errors"
	"testing"
	"testing/synctest"
	"time"

	"github.com/sagernet/sing-box/adapter"
	M "github.com/sagernet/sing/common/metadata"
)

func waitingGroup(t *testing.T) (*group, *fakePlatform) {
	g, p := fixture(t)
	g.signals = NewSignals(5*time.Second, 3*time.Second)
	for i := range 2 {
		p.generation[i].Store(0)
	}
	g.syncReadyLocked()
	return g, p
}
func change(g *group, p *fakePlatform, wifi, cell int64) {
	g.mu.Lock()
	defer g.mu.Unlock()
	p.generation[0].Store(wifi)
	p.generation[1].Store(cell)
	g.syncReadyLocked()
}
func TestFirstReadyBroadcast(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		g, p := waitingGroup(t)
		for i := range pendingLimit {
			go func() {
				d := M.ParseSocksaddr("192.0.2.1:53")
				if i%2 == 0 {
					c, e := g.DialContext(t.Context(), "tcp", d)
					if e != nil {
						t.Error(e)
						return
					}
					c.Close()
				} else {
					c, e := g.ListenPacket(t.Context(), d)
					if e != nil {
						t.Error(e)
						return
					}
					c.Close()
				}
			}()
		}
		synctest.Wait()
		if g.signals.pending.Load() != pendingLimit {
			t.Fatal(g.signals.Snapshot())
		}
		if _, e := g.await(t.Context()); e != queueFull {
			t.Fatal(e)
		}
		time.Sleep(500 * time.Millisecond)
		change(g, p, 1, 0)
		synctest.Wait()
		if g.signals.Snapshot() != "0,256,0,0,1,256" {
			t.Fatal(g.signals.Snapshot())
		}
	})
}
func TestSharedDeadlines(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		g, p := waitingGroup(t)
		start := time.Now()
		time.Sleep(4 * time.Second)
		if _, e := g.await(t.Context()); e != unavailable || time.Since(start) != 5*time.Second {
			t.Fatal(e)
		}
		if _, e := g.await(t.Context()); e != unavailable || time.Since(start) != 5*time.Second {
			t.Fatal(e)
		}
		change(g, p, 0, 1)
		if l, e := g.await(t.Context()); e != nil || l.id != 1 {
			t.Fatal(e)
		}
		change(g, p, 0, 0)
		time.Sleep(time.Second)
		change(g, p, 0, 0)
		if _, e := g.await(t.Context()); e != unavailable || time.Since(start) != 8*time.Second {
			t.Fatal(e)
		}
		if g.signals.Snapshot() != "0,0,1,1,0,1" {
			t.Fatal(g.signals.Snapshot())
		}
	})
}
func TestPolicyChangeWhileWaiting(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		g, p := waitingGroup(t)
		change(g, p, 1, 0)
		direct, err := newWifiDirect(policyPlatform{p, -1, "direct"}, g.ready[0])
		if err != nil {
			t.Fatal(err)
		}
		change(g, p, 0, 0)
		go func() {
			time.Sleep(time.Second)
			change(g, p, 2, 0) // old Direct generation is not authorized
			time.Sleep(time.Second)
			change(g, p, 0, 1)
		}()
		if l, e := g.await(t.Context()); e != nil || l.id != 1 || direct.valid() {
			t.Fatal("stale link", e)
		}
		change(g, p, 0, 0)
		go func() { time.Sleep(time.Second); change(g, p, 1, 0) }()
		if l, e := g.await(t.Context()); e != nil || l.id != 0 {
			t.Fatal("Wi-Fi only", e)
		}
	})
}
func TestBootstrapCancellationAndStop(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		for range 10 {
			g, _ := waitingGroup(t)
			start := time.Now()
			if _, e := g.await(context.WithValue(t.Context(), bootstrapKey{}, true)); e != unavailable || time.Since(start) != 0 {
				t.Fatal("bootstrap waited")
			}
			ctx, cancel := context.WithTimeout(t.Context(), 100*time.Millisecond)
			if _, e := g.await(ctx); !errors.Is(e, context.DeadlineExceeded) {
				t.Fatal(e)
			}
			cancel()
			ctx2, cancel2 := context.WithCancel(t.Context())
			go func() {
				if _, e := g.await(ctx2); e != context.Canceled {
					t.Error(e)
				}
			}()
			synctest.Wait()
			cancel2()
			synctest.Wait()
			go func() {
				if _, e := g.await(t.Context()); e != context.Canceled {
					t.Error(e)
				}
			}()
			synctest.Wait()
			g.signals.Stop()
			synctest.Wait()
			g.mu.Lock()
			g.finishLocked()
			g.mu.Unlock()
			if g.signals.pending.Load() != 0 || time.Since(start) != 100*time.Millisecond {
				t.Fatal("leaked waiter")
			}
		}
	})
}

func TestCellFirstAndOff(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		g, p := waitingGroup(t)
		go func() { time.Sleep(40 * time.Millisecond); change(g, p, 0, 1) }()
		start := time.Now()
		if l, e := g.await(t.Context()); e != nil || l.id != 1 || time.Since(start) != 40*time.Millisecond {
			t.Fatal(e)
		}
		g.signals.recovery = 0
		change(g, p, 0, 0)
		if _, e := g.await(t.Context()); e != unavailable || time.Since(start) != 40*time.Millisecond {
			t.Fatal(e)
		}
		off := &group{platform: p, signals: NewSignals(0, 0)}
		if _, e := off.await(t.Context()); e != unavailable || off.signals.pending.Load() != 0 {
			t.Fatal(e)
		}
	})
}

func TestWatcherSignalAndRecursiveBootstrap(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		for range 5 {
			p := &fakePlatform{}
			g := &group{platform: p, ctx: t.Context(), signals: NewSignals(5*time.Second, 3*time.Second)}
			built := make(chan int32, 1)
			g.build = func(l *link, _ *adapter.Scope) (adapter.Outbound, error) {
				// A recursive resolver or probe must fail immediately even with a live window.
				if _, e := g.DialContext(l.ctx, "tcp", M.ParseSocksaddr("bootstrap.example:53")); e != unavailable {
					t.Error(e)
				}
				built <- l.id
				return nil, unavailable
			}
			scope := adapter.NewScope(t.Context(), nil)
			start := time.Now()
			if e := g.Start(adapter.StartStateStarted, scope); e != nil {
				t.Fatal(e)
			}
			synctest.Wait()
			p.generation[0].Store(1)
			g.signals.Notify()
			synctest.Wait()
			if len(built) != 1 || <-built != 0 || time.Since(start) != 0 {
				t.Fatal("missed immediate callback")
			}
			go func() {
				if _, e := g.await(t.Context()); e != context.Canceled {
					t.Error(e)
				}
			}()
			synctest.Wait()
			if e := scope.Close(); e != nil {
				t.Fatal(e)
			}
			synctest.Wait()
			if g.signals.pending.Load() != 0 {
				t.Fatal("pending on shutdown")
			}
		}
	})
}
