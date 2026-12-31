package multipath

import (
	"context"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/service"
)

const kind = "nekobox-multipath"
const tag = "proxy"

type settings struct{}

func supported(p option.Outbound) bool {
	switch p.Type {
	case "vless", "vmess", "trojan", "tuic", "anytls":
	case "shadowsocks":
		if p.Options.(*option.ShadowsocksOutboundOptions).Plugin != "" {
			return false
		}
	case "hysteria2":
		h := p.Options.(*option.Hysteria2OutboundOptions)
		if h.Realm != nil || len(h.ServerPorts) > 0 {
			return false
		}
	default:
		return false
	}
	dial, ok := p.Options.(option.DialerOptionsWrapper)
	if !ok || dial.TakeDialerOptions().Detour != "" {
		return false
	}
	server, ok := p.Options.(option.ServerOptionsWrapper)
	return ok && server.TakeServerOptions().Build().IsValid() && server.TakeServerOptions().ServerPort != 0
}

func secureDNS(d option.DNSServerOptions) bool {
	switch opt := d.Options.(type) {
	case *option.BalancerDNSServerOptions:
		for _, child := range opt.Servers {
			if !secureDNS(child) {
				return false
			}
		}
		return len(opt.Servers) > 0
	case *option.RemoteDNSServerOptions, *option.RemoteTLSDNSServerOptions, *option.RemoteHTTPSDNSServerOptions:
		d.Options.(option.DialerOptionsWrapper).ReplaceDialerOptions(option.DialerOptions{Detour: tag})
		return true
	}
	return false
}

// Configure operates on a fresh, decoded configuration. No stored preferences
// or subscription data are rewritten. Unsupported profiles leave a closed TUN.
func Configure(ctx context.Context, o *option.Options, reg *outbound.Registry, platform Platform, selected string) {
	var profile option.Outbound
	blocked := map[string]bool{}
	for _, p := range o.Outbounds {
		if p.Tag == selected && selected != "" {
			profile = p
		}
		if p.Type == "block" {
			blocked[p.Tag] = true
		}
	}
	raw, err := profile.MarshalJSONContext(ctx)
	valid := supported(profile) && err == nil
	route := &option.RouteOptions{Final: tag, AutoDetectInterface: true}
	if o.Route != nil {
		route.FindProcess = o.Route.FindProcess
		route.RuleSet = o.Route.RuleSet
		for _, set := range route.RuleSet {
			if set.Type == "remote" {
				valid = false
				route.RuleSet = nil
				break
			}
		}
		for _, r := range o.Route.Rules {
			a := &r.DefaultOptions.RuleAction
			if r.Type == "logical" {
				a = &r.LogicalOptions.RuleAction
			}
			switch a.Action {
			case "route", "", "bypass":
				if blocked[a.RouteOptions.Outbound] {
					*a = option.RuleAction{Action: "reject"}
				} else {
					*a = option.RuleAction{Action: "route", RouteOptions: option.RouteActionOptions{Outbound: tag}}
				}
			case "resolve":
				a.ResolveOptions.Server = ""
			case "sniff", "reject", "hijack-dns", "route-options":
			default:
				continue
			}
			route.Rules = append(route.Rules, r)
		}
	}
	if !valid {
		route.Rules = nil
	}
	hijack := option.Rule{Type: "default"}
	hijack.DefaultOptions.Port = []uint16{53}
	hijack.DefaultOptions.Action = "hijack-dns"
	route.Rules = append([]option.Rule{hijack}, route.Rules...)
	dns := &option.DNSOptions{}
	if o.DNS != nil {
		dns.DNSClientOptions = o.DNS.DNSClientOptions
		dns.ReverseMapping = o.DNS.ReverseMapping
		for _, server := range o.DNS.Servers {
			if server.Tag == "dns-remote" && secureDNS(server) {
				dns.Servers = []option.DNSServerOptions{server}
				dns.Final = server.Tag
				break
			}
		}
	}
	if len(dns.Servers) == 0 {
		// Never let sing-box install its implicit local DNS fallback.
		valid = false
		stub := &option.RemoteDNSServerOptions{}
		stub.Server = "192.0.2.1"
		stub.Detour = tag
		dns.Servers = []option.DNSServerOptions{{Type: "udp", Tag: "closed", Options: stub}}
	}
	clean := option.Options{Log: o.Log, Route: route, DNS: dns, Outbounds: []option.Outbound{{Tag: tag, Type: kind, Options: &settings{}}}}
	for _, in := range o.Inbounds {
		if in.Type == "tun" {
			clean.Inbounds = append(clean.Inbounds, in)
		}
	}
	*o = clean
	outbound.Register(reg, kind, func(parent context.Context, router adapter.Router, logger log.ContextLogger, name string, _ settings) (adapter.Outbound, error) {
		g := &group{Adapter: outbound.NewAdapter(kind, name, []string{"tcp", "udp"}, nil), ctx: parent, platform: platform}
		if valid {
			g.build = func(l *link, scope *adapter.Scope) (adapter.Outbound, error) {
				// Re-decode for every generation: even nested TLS and mux options are private.
				child := service.ExtendContext(l.ctx)
				var p option.Outbound
				if err := p.UnmarshalJSONContext(child, raw); err != nil {
					return nil, err
				}
				t := &transport{Adapter: outbound.NewAdapter("endpoint", privateTag, []string{"tcp", "udp"}, nil), platform: platform, link: l, endpoint: p.Options.(option.ServerOptionsWrapper).TakeServerOptions().Build()}
				service.MustRegister[adapter.OutboundManager](child, isolated{service.FromContext[adapter.OutboundManager](child), t})
				p.Options.(option.DialerOptionsWrapper).ReplaceDialerOptions(option.DialerOptions{Detour: privateTag})
				proxy, err := reg.CreateOutbound(child, router, logger, name, p.Type, p.Options)
				if err != nil {
					return nil, err
				}
				if lifecycle, ok := proxy.(adapter.Lifecycle); ok {
					for _, stage := range adapter.ListStartStages {
						if err = lifecycle.Start(stage, scope); err != nil {
							return nil, err
						}
					}
				}
				return proxy, nil
			}
		}
		return g, nil
	})
}
