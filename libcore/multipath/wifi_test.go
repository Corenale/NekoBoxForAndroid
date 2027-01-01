package multipath

import (
	"errors"
	M "github.com/sagernet/sing/common/metadata"
	"testing"
)

type policyPlatform struct {
	*fakePlatform
	preference int32
	route      string
}

func (p policyPlatform) Preferred() int32       { return p.preference }
func (p policyPlatform) WifiRoute(int64) string { return p.route }
func TestPreferredFailover(t *testing.T) {
	g, p := fixture(t)
	for _, id := range []int32{0, 1} {
		g.platform = policyPlatform{p, id, ""}
		for range 8 {
			if l, e := g.pick(); e != nil || l.id != id {
				t.Fatal("standby selected")
			}
		}
		p.generation[id].Store(0)
		if l, e := g.pick(); e != nil || l.id == id {
			t.Fatal("no failover")
		}
		p.generation[id].Store(1)
	}
}
func TestTrustedWifiOnly(t *testing.T) {
	g, p := fixture(t)
	platform := policyPlatform{p, -1, "direct"}
	if _, e := newWifiDirect(platform, g.ready[1]); e == nil {
		t.Fatal("cellular direct")
	}
	if _, e := newWifiDirect(p, g.ready[0]); e == nil {
		t.Fatal("untrusted direct")
	}
	w, e := newWifiDirect(platform, g.ready[0])
	if e != nil {
		t.Fatal(e)
	}
	for _, addr := range []string{"192.0.2.2:443", "[2001:db8::1]:443"} {
		d := M.ParseSocksaddr(addr)
		for _, n := range []string{"tcp", "udp"} {
			if _, e = w.DialContext(t.Context(), n, d); !errors.Is(e, denied) {
				t.Fatal(e)
			}
		}
		if _, e = w.ListenPacket(t.Context(), d); !errors.Is(e, denied) {
			t.Fatal(e)
		}
	}
	p.generation[0].Store(2)
	if w.valid() {
		t.Fatal("stale wifi accepted")
	}
	if _, e = w.DialContext(t.Context(), "tcp", M.ParseSocksaddr("192.0.2.2:443")); e == nil {
		t.Fatal("stale socket")
	}
}
