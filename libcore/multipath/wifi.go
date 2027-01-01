package multipath

import (
	"context"
	"net"
	"net/netip"
	"strings"

	"github.com/sagernet/sing-box/adapter/outbound"
	M "github.com/sagernet/sing/common/metadata"
)

// This is never registered as a routable sing-box outbound. Neither a JSON
// profile nor a cellular link can authorize it.
type wifiDirect struct{ transport }

func newWifiDirect(p Platform, l *link) (*wifiDirect, error) {
	if l.id != 0 || l.generation <= 0 || p.Generation(0) != l.generation || p.WifiRoute(l.generation) != "direct" {
		return nil, unavailable
	}
	return &wifiDirect{transport{Adapter: outbound.NewAdapter("wifi-direct", "wifi", []string{"tcp", "udp"}, nil), platform: p, link: l}}, nil
}

func (w *wifiDirect) valid() bool {
	return w.link.id == 0 && w.link.ctx.Err() == nil && w.platform.Generation(0) == w.link.generation
}

func (w *wifiDirect) DialContext(ctx context.Context, network string, d M.Socksaddr) (net.Conn, error) {
	if !w.valid() {
		return nil, unavailable
	}
	// Reuse the existing protected, explicitly bound dialer with a per-call
	// destination. Its resolver always runs on the same physical network.
	t := w.transport
	t.endpoint = d
	t.userDestination = true
	c, err := t.DialContext(ctx, network, d)
	if err != nil {
		return nil, err
	}
	if !w.valid() {
		c.Close()
		return nil, unavailable
	}
	return &wifiStream{c, w}, nil
}

type wifiStream struct {
	net.Conn
	wifi *wifiDirect
}

func (c *wifiStream) Write(b []byte) (int, error) {
	if !c.wifi.valid() {
		return 0, unavailable
	}
	return c.Conn.Write(b)
}

type wifiPackets struct {
	net.PacketConn
	wifi  *wifiDirect
	owner *lease
}

func (c *wifiPackets) Close() error { return c.owner.Close() }
func (c *wifiPackets) WriteTo(b []byte, a net.Addr) (int, error) {
	d := M.SocksaddrFromNet(a)
	ip, err := c.wifi.resolve(d)
	if err != nil {
		return 0, err
	}
	if !c.wifi.valid() {
		return 0, unavailable
	}
	return c.PacketConn.WriteTo(b, net.UDPAddrFromAddrPort(netip.AddrPortFrom(ip, d.Port)))
}
func (w *wifiDirect) resolve(d M.Socksaddr) (netip.Addr, error) {
	if !w.valid() {
		return netip.Addr{}, unavailable
	}
	ip := d.Addr
	if d.IsFqdn() {
		result, err := w.platform.ResolveEndpoint(d.Fqdn, 0, w.link.generation)
		if err != nil {
			return netip.Addr{}, errDNS
		}
		fields := strings.Fields(result)
		if len(fields) == 0 {
			return netip.Addr{}, errDNS
		}
		ip, _ = netip.ParseAddr(fields[0])
	}
	if !ip.IsValid() || ip.IsLoopback() || ip.IsUnspecified() || ip.IsMulticast() {
		return netip.Addr{}, unavailable
	}
	return ip.Unmap(), nil
}
func (w *wifiDirect) ListenPacket(ctx context.Context, d M.Socksaddr) (net.PacketConn, error) {
	ip, err := w.resolve(d)
	if err != nil {
		return nil, err
	}
	family, address := "udp4", "0.0.0.0:0"
	if ip.Is6() {
		family, address = "udp6", "[::]:0"
	}
	lc := net.ListenConfig{Control: w.control}
	c, err := lc.ListenPacket(ctx, family, address)
	if err != nil {
		return nil, err
	}
	owner, err := w.link.track(c, false)
	if err != nil {
		return nil, err
	}
	return &wifiPackets{c, w, owner}, nil
}
