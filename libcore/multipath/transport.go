package multipath

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"strings"
	"syscall"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	M "github.com/sagernet/sing/common/metadata"
)

// Only the child profile's private registry sees this detour. It cannot be
// selected by a route, and cannot connect to an application destination.
const privateTag = "mp-endpoint"

type isolated struct {
	adapter.OutboundManager
	transport *transport
}

func (m isolated) Outbound(tag string) (adapter.Outbound, bool) {
	if tag != privateTag {
		return nil, false
	}
	return m.transport, true
}

type transport struct {
	outbound.Adapter
	platform        Platform
	link            *link
	endpoint        M.Socksaddr
	userDestination bool
}

func (t *transport) control(_, _ string, c syscall.RawConn) error {
	var bindErr error
	if err := c.Control(func(fd uintptr) {
		if t.link.ctx.Err() != nil {
			bindErr = unavailable
			return
		}
		bindErr = t.platform.BindTransport(int32(fd), t.link.id, t.link.generation)
	}); err != nil {
		return err
	}
	if bindErr != nil {
		return fmt.Errorf("%w: %w", errBind, bindErr)
	}
	return nil
}
func (t *transport) DialContext(ctx context.Context, network string, d M.Socksaddr) (net.Conn, error) {
	if d != t.endpoint || d.Port == 0 || (network != "tcp" && network != "udp") {
		return nil, unavailable
	}
	l := t.link
	if l.ctx.Err() != nil {
		return nil, unavailable
	}
	addresses := []string{d.Addr.String()}
	if d.IsFqdn() {
		result, err := t.platform.ResolveEndpoint(d.Fqdn, l.id, l.generation)
		if err != nil {
			if !t.userDestination && ctx.Value(sampleKey{}) == nil {
				l.failEndpoint()
			}
			return nil, fmt.Errorf("%w: %w", errDNS, err)
		}
		addresses = strings.Fields(result)
	}
	dial := net.Dialer{Control: t.control, Timeout: 8 * time.Second}
	var last error = unavailable
	for _, raw := range addresses {
		ip, err := netip.ParseAddr(raw)
		if err != nil || ip.IsLoopback() || ip.IsUnspecified() || ip.IsMulticast() {
			continue
		}
		c, err := dial.DialContext(ctx, network, netip.AddrPortFrom(ip, d.Port).String())
		if err != nil {
			last = err
			continue
		}
		owner, err := l.track(c, false)
		if err != nil {
			return nil, err
		}
		return &stream{c, owner}, nil
	}
	// Stop assigning new flows until an end-to-end probe succeeds.
	if ctx.Err() == nil {
		if !t.userDestination && ctx.Value(sampleKey{}) == nil {
			l.failEndpoint()
		}
	}
	return nil, fmt.Errorf("%w: %w", errServer, last)
}
func (t *transport) ListenPacket(context.Context, M.Socksaddr) (net.PacketConn, error) {
	return nil, errors.New("unconnected endpoint sockets are forbidden")
}
