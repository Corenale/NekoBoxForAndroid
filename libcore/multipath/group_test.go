package multipath

import (
	"context"
	"errors"
	"net"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/protocol/shadowsocks"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/service"
)

type fakePlatform struct {
	generation [2]atomic.Int64
	binds      atomic.Int64
}

func (p *fakePlatform) Generation(i int32) int64 { return p.generation[i].Load() }

var denied = errors.New("bind rejected")

func (p *fakePlatform) BindTransport(fd, id int32, gen int64) error        { p.binds.Add(1); return denied }
func (*fakePlatform) ResolveEndpoint(string, int32, int64) (string, error) { return "192.0.2.1", nil }
func (*fakePlatform) Report(int32, int64, string, int64, int64, int64)     {}

type mockProxy struct {
	outbound.Adapter
	writes atomic.Int64
	closes atomic.Int64
}
type mockSocket struct {
	net.Conn
	p *mockProxy
}

func (c *mockSocket) Write(b []byte) (int, error)               { c.p.writes.Add(1); return len(b), nil }
func (c *mockSocket) Read(b []byte) (int, error)                { return copy(b, "123"), nil }
func (c *mockSocket) Close() error                              { c.p.closes.Add(1); return nil }
func (c *mockSocket) WriteTo(b []byte, _ net.Addr) (int, error) { return c.Write(b) }
func (c *mockSocket) ReadFrom(b []byte) (int, net.Addr, error)  { n, e := c.Read(b); return n, nil, e }
func (p *mockProxy) DialContext(context.Context, string, M.Socksaddr) (net.Conn, error) {
	return &mockSocket{p: p}, nil
}
func (p *mockProxy) ListenPacket(context.Context, M.Socksaddr) (net.PacketConn, error) {
	return &mockSocket{p: p}, nil
}
func fixture(t *testing.T) (*group, *fakePlatform) {
	p := &fakePlatform{}
	g := &group{platform: p}
	for i := range 2 {
		p.generation[i].Store(1)
		l := newLink(t.Context(), int32(i), 1, &g.stats[i])
		l.proxy = &mockProxy{}
		g.ready[i] = l
		t.Cleanup(l.stop)
	}
	return g, p
}
func TestRoundRobinLossAndNewGeneration(t *testing.T) {
	g, p := fixture(t)
	for i := range 100 {
		l, e := g.pick()
		if e != nil || int(l.id) != i%2 {
			t.Fatalf("selection %d: %v %v", i, l, e)
		}
	}
	p.generation[0].Store(0)
	for range 4 {
		if l, e := g.pick(); e != nil || l.id != 1 {
			t.Fatal("lost wifi selected")
		}
	}
	p.generation[1].Store(0)
	if _, e := g.pick(); !errors.Is(e, unavailable) {
		t.Fatal("no network must block")
	}
	p.generation[0].Store(2)
	if _, e := g.pick(); e == nil {
		t.Fatal("stale generation reused")
	}
	g.ready[0] = newLink(t.Context(), 0, 2, &g.stats[0])
	defer g.ready[0].stop()
	if l, e := g.pick(); e != nil || l.generation != 2 {
		t.Fatal("restored generation not selected")
	}
}
func TestStickyTCPAndUDP(t *testing.T) {
	g, p := fixture(t)
	wifi := g.ready[0].proxy.(*mockProxy)
	cell := g.ready[1].proxy.(*mockProxy)
	c, e := g.DialContext(t.Context(), "tcp", M.Socksaddr{})
	if e != nil {
		t.Fatal(e)
	}
	u, e := g.ListenPacket(t.Context(), M.Socksaddr{})
	if e != nil {
		t.Fatal(e)
	}
	for range 8 {
		c.Write([]byte("a"))
		u.WriteTo([]byte("bb"), nil)
		u.ReadFrom(make([]byte, 4))
	}
	if wifi.writes.Load() != 8 || cell.writes.Load() != 8 || g.stats[0].up.Load() != 8 || g.stats[1].up.Load() != 16 || g.stats[1].down.Load() != 24 {
		t.Fatal("mixed streams or counters")
	}
	p.generation[0].Store(0)
	g.ready[0].stop()
	if wifi.closes.Load() != 1 || cell.closes.Load() != 0 || g.stats[1].active.Load() != 1 {
		t.Fatal("unrelated session closed")
	}
	c.Close()
	u.Close()
	u.Close()
	if wifi.closes.Load() != 1 || cell.closes.Load() != 1 || g.stats[1].active.Load() != 0 {
		t.Fatal("incorrect cleanup")
	}
}
func TestConcurrentLoss(t *testing.T) {
	g, p := fixture(t)
	var wg sync.WaitGroup
	for i := range 12 {
		wg.Go(func() {
			for n := range 500 {
				p.generation[i%2].Store(int64(n % 2))
				if c, e := g.DialContext(t.Context(), "tcp", M.Socksaddr{}); e == nil {
					c.Close()
				}
				if n == 300 {
					g.ready[i%2].stop()
				}
			}
		})
	}
	wg.Wait()
	for _, l := range g.ready {
		if l.live != nil || l.stats.active.Load() != 0 || l.ctx.Err() == nil {
			t.Fatal("leaked lease")
		}
	}
}
func TestNoDirectOrLocalDNS(t *testing.T) {
	for _, typ := range []string{"direct", "socks", "http", "unknown", ""} {
		if supported(option.Outbound{Type: typ}) {
			t.Fatalf("allowed %s", typ)
		}
	}
	if secureDNS(option.DNSServerOptions{Options: &option.LocalDNSServerOptions{}}) {
		t.Fatal("local DNS allowed")
	}
	child := &option.RemoteHTTPSDNSServerOptions{}
	child.Detour = "direct"
	if !secureDNS(option.DNSServerOptions{Options: &option.BalancerDNSServerOptions{Servers: []option.DNSServerOptions{{Options: child}}}}) || child.Detour != tag {
		t.Fatal("DNS not tunneled")
	}
}
func TestPrivateTransportCannotDialUserDestination(t *testing.T) {
	g, p := fixture(t)
	dest := M.ParseSocksaddr("server.example:443")
	d := transport{platform: p, link: g.ready[1], endpoint: dest}
	if _, e := d.DialContext(t.Context(), "tcp", M.ParseSocksaddr("app.example:443")); e == nil || p.binds.Load() != 0 {
		t.Fatal("user destination reached transport")
	}
	for _, network := range []string{"tcp", "udp"} {
		if _, e := d.DialContext(t.Context(), network, dest); !errors.Is(e, denied) {
			t.Fatal("ignored bind failure", e)
		}
	}
	if p.binds.Load() != 2 {
		t.Fatal("bind skipped")
	}
}
func TestIsolatedProfileRegistries(t *testing.T) {
	reg := outbound.NewRegistry()
	ctx := service.ContextWith[option.OutboundOptionsRegistry](t.Context(), reg)
	var seen []adapter.Outbound
	outbound.Register(reg, "vless", func(ctx context.Context, _ adapter.Router, _ log.ContextLogger, _ string, opt option.VLESSOutboundOptions) (adapter.Outbound, error) {
		tr, ok := service.FromContext[adapter.OutboundManager](ctx).Outbound(opt.Detour)
		if !ok {
			t.Fatal("missing private transport")
		}
		seen = append(seen, tr)
		return &mockProxy{}, nil
	})
	server := &option.RemoteDNSServerOptions{}
	server.Server = "1.1.1.1"
	opts := option.Options{DNS: &option.DNSOptions{}, Outbounds: []option.Outbound{{Type: "direct", Tag: "direct"}, {Type: "vless", Tag: "selected", Options: &option.VLESSOutboundOptions{ServerOptions: option.ServerOptions{Server: "example.com", ServerPort: 443}}}}}
	opts.DNS.Servers = []option.DNSServerOptions{{Type: "udp", Tag: "dns-remote", Options: server}}
	Configure(ctx, &opts, reg, policyPlatform{&fakePlatform{}, -1, `{"type":"vless","server":"wifi.example","server_port":8443}`}, "selected")
	if len(opts.Outbounds) != 1 || opts.Route.Final != tag || server.Detour != tag {
		t.Fatal("unsafe route graph")
	}
	ob, e := reg.CreateOutbound(ctx, nil, nil, tag, kind, opts.Outbounds[0].Options)
	if e != nil {
		t.Fatal(e)
	}
	g := ob.(*group)
	if g.build == nil {
		t.Fatal("profile rejected")
	}
	for i := range 2 {
		l := newLink(ctx, int32(i), 1, &g.stats[i])
		defer l.stop()
		scope := adapter.NewScope(ctx, nil)
		defer scope.Close()
		if _, e = g.build(l, scope); e != nil {
			t.Fatal(e)
		}
	}
	if seen[0].(*transport).endpoint.Fqdn != "wifi.example" || seen[1].(*transport).endpoint.Fqdn != "example.com" {
		t.Fatal("wrong channel profile")
	}
	if seen[0] == seen[1] || service.FromContext[adapter.OutboundManager](ctx) != nil {
		t.Fatal("shared transport")
	}
}

// Exercise the actual patched sing-box protocol and detour, without allowing
// the test socket to leave the host. Control rejects it before connect.
func TestSingBoxShadowsocksBinding(t *testing.T) {
	reg := outbound.NewRegistry()
	shadowsocks.RegisterOutbound(reg)
	ctx := service.ContextWith[option.OutboundOptionsRegistry](t.Context(), reg)
	dns := &option.RemoteDNSServerOptions{}
	dns.Server = "1.1.1.1"
	opts := option.Options{DNS: &option.DNSOptions{}, Outbounds: []option.Outbound{{Type: "shadowsocks", Tag: "selected", Options: &option.ShadowsocksOutboundOptions{ServerOptions: option.ServerOptions{Server: "example.com", ServerPort: 443}, Method: "aes-128-gcm", Password: "test"}}}}
	opts.DNS.Servers = []option.DNSServerOptions{{Type: "udp", Tag: "dns-remote", Options: dns}}
	p := &fakePlatform{}
	Configure(ctx, &opts, reg, p, "selected")
	ob, e := reg.CreateOutbound(ctx, nil, log.NewNOPFactory().NewLogger("test"), tag, kind, opts.Outbounds[0].Options)
	if e != nil {
		t.Fatal(e)
	}
	g := ob.(*group)
	l := newLink(ctx, 1, 1, &g.stats[1])
	defer l.stop()
	scope := adapter.NewScope(ctx, nil)
	defer scope.Close()
	proxy, e := g.build(l, scope)
	if e != nil {
		t.Fatal(e)
	}
	dest := M.ParseSocksaddr("user.example:443")
	if _, e = proxy.DialContext(ctx, "tcp", dest); !errors.Is(e, denied) {
		t.Fatalf("tcp: %v", e)
	}
	if _, e = proxy.ListenPacket(ctx, dest); !errors.Is(e, denied) {
		t.Fatalf("udp: %v", e)
	}
	if p.binds.Load() != 2 {
		t.Fatal("expected separate protected sockets")
	}
}

func TestClosedGraphWithoutSelectedVPN(t *testing.T) {
	reg := outbound.NewRegistry()
	ctx := service.ContextWith[option.OutboundOptionsRegistry](t.Context(), reg)
	for _, selected := range []string{"", "direct"} {
		opts := option.Options{DNS: &option.DNSOptions{}, Outbounds: []option.Outbound{{Type: "direct", Tag: "direct"}}}
		opts.DNS.Servers = []option.DNSServerOptions{{Type: "local", Tag: "dns-remote", Options: &option.LocalDNSServerOptions{}}}
		Configure(ctx, &opts, reg, &fakePlatform{}, selected)
		if len(opts.Outbounds) != 1 || len(opts.DNS.Servers) != 1 || opts.DNS.Servers[0].Options.(*option.RemoteDNSServerOptions).Detour != tag {
			t.Fatal("default resolver or direct outbound survived")
		}
		ob, e := reg.CreateOutbound(ctx, nil, nil, tag, kind, opts.Outbounds[0].Options)
		if e != nil {
			t.Fatal(e)
		}
		if ob.(*group).build != nil {
			t.Fatal("direct profile accepted")
		}
		if _, e = ob.DialContext(ctx, "tcp", M.ParseSocksaddr("user.example:443")); !errors.Is(e, unavailable) {
			t.Fatal("expected closed graph")
		}
	}
}

func TestFailedEndpointWithdrawnUntilProbe(t *testing.T) {
	g, _ := fixture(t)
	l := g.ready[0]
	d := transport{platform: g.platform, link: l, endpoint: M.ParseSocksaddr("[2001:db8::1]:443")}
	if _, err := d.DialContext(t.Context(), "tcp", d.endpoint); err == nil {
		t.Fatal("bind should fail")
	}
	for range 5 {
		if selected, err := g.pick(); err != nil || selected.id != 1 {
			t.Fatal("failed channel still eligible")
		}
	}
}

func TestManagerShutdown(t *testing.T) {
	p := &fakePlatform{}
	for i := range 2 {
		p.generation[i].Store(1)
	}
	started := make(chan int32, 2)
	closed := make(chan int32, 2)
	g := &group{platform: p, ctx: t.Context(), build: func(l *link, scope *adapter.Scope) (adapter.Outbound, error) {
		scope.Add(func() error { closed <- l.id; return nil })
		started <- l.id
		return nil, unavailable
	}}
	scope := adapter.NewScope(t.Context(), nil)
	if err := g.Start(adapter.StartStateStarted, scope); err != nil {
		t.Fatal(err)
	}
	for range 2 {
		select {
		case <-started:
		case <-time.After(3 * time.Second):
			t.Fatal("watcher did not start")
		}
	}
	if err := scope.Close(); err != nil {
		t.Fatal(err)
	}
	if len(closed) != 2 || <-closed == <-closed {
		t.Fatal("missing or duplicate cleanup")
	}
}

func TestVPNOnlyRoutesAndResolverRules(t *testing.T) {
	reg := outbound.NewRegistry()
	server := &option.RemoteHTTPSDNSServerOptions{}
	server.Server = "dns.example"
	server.Detour = "direct"
	dns := &option.DNSOptions{}
	dns.Final = "dns-local"
	dns.Servers = []option.DNSServerOptions{
		{Type: "local", Tag: "dns-local", Options: &option.LocalDNSServerOptions{}},
		{Type: "https", Tag: "dns-remote", Options: server},
		{Type: "hosts", Tag: "hosts", Options: &option.HostsDNSServerOptions{}},
	}
	dnsRule := option.DNSRule{Type: "default"}
	dnsRule.DefaultOptions.Action = "route"
	dnsRule.DefaultOptions.RouteOptions.Server = "dns-local"
	dns.Rules = []option.DNSRule{dnsRule}
	direct := option.Rule{Type: "default"}
	direct.DefaultOptions.Action = "route"
	direct.DefaultOptions.RouteOptions.Outbound = "direct"
	reject := option.Rule{Type: "logical"}
	reject.LogicalOptions.Action = "reject"
	profile := &option.VLESSOutboundOptions{ServerOptions: option.ServerOptions{Server: "example.com", ServerPort: 443}}
	opts := option.Options{DNS: dns, Route: &option.RouteOptions{Rules: []option.Rule{direct, reject}, Final: "direct"}, Outbounds: []option.Outbound{
		{Tag: "direct", Type: "direct"}, {Tag: "selected", Type: "vless", Options: profile},
	}, Inbounds: []option.Inbound{{Type: "mixed"}, {Type: "tun", Options: &option.TunInboundOptions{}}}}
	Configure(t.Context(), &opts, reg, &fakePlatform{}, "selected")
	if len(opts.Inbounds) != 1 || opts.Inbounds[0].Type != "tun" || len(opts.Outbounds) != 1 || opts.Route.Final != tag {
		t.Fatal("unexpected routing graph")
	}
	if len(opts.Route.Rules) != 3 || opts.Route.Rules[0].DefaultOptions.Action != "hijack-dns" || opts.Route.Rules[1].DefaultOptions.RouteOptions.Outbound != tag || opts.Route.Rules[2].LogicalOptions.Action != "reject" {
		t.Fatal("unsafe route actions")
	}
	if len(opts.DNS.Servers) != 2 || server.Detour != tag || opts.DNS.Final != "dns-remote" || opts.DNS.Rules[0].DefaultOptions.RouteOptions.Server != "dns-remote" {
		t.Fatal("unsafe DNS actions")
	}
}
func (*fakePlatform) ProbeHosts() string     { return "" }
func (*fakePlatform) Preferred() int32       { return -1 }
func (*fakePlatform) WifiRoute(int64) string { return "" }
