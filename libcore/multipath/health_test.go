package multipath

import (
	"context"
	"crypto/tls"
	"github.com/sagernet/sing-box/adapter"
	"net"
	"testing"
)

func TestHealthFallback(t *testing.T) {
	for _, reason := range []string{"timeout", "tls", "resource", "dns", "bind", "server"} {
		calls := 0
		got := checkHosts(t.Context(), probeHosts(""), func(context.Context, string) string {
			calls++
			if calls == 1 {
				return reason
			}
			return ""
		}, func(string) {})
		if reason == "dns" || reason == "bind" || reason == "server" {
			if got != reason || calls != 1 {
				t.Fatal(reason)
			}
		} else if got != "" || calls != 2 {
			t.Fatal(reason)
		}
	}
	if classify(&tls.CertificateVerificationError{}, true) != "tls" || classify(context.DeadlineExceeded, false) != "timeout" || classify(errDNS, false) != "dns" {
		t.Fatal("classification")
	}
	for i, want := range []int{2, 5, 10, 15, 30, 30} {
		if retryDelay(i+1) != want {
			t.Fatal(i)
		}
	}
}
func TestGenerationChangeDuringDial(t *testing.T) {
	g, p := fixture(t)
	calls := 0
	c, lease, e := openSession(g, t.Context(), func(ctx context.Context, o adapter.Outbound) (net.Conn, error) {
		calls++
		p.generation[0].Store(2)
		return &mockSocket{p: o.(*mockProxy)}, nil
	})
	if e != nil || calls != 2 || lease.l.id != 1 || g.stats[0].active.Load() != 0 {
		t.Fatal("stale dial")
	}
	_ = c
	lease.Close()
}
func TestCancelledProbe(t *testing.T) {
	ctx, cancel := context.WithCancel(t.Context())
	calls := 0
	checkHosts(ctx, probeHosts(""), func(context.Context, string) string { calls++; cancel(); return "timeout" }, func(string) {})
	if calls != 1 {
		t.Fatal(calls)
	}
}
