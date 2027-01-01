package multipath

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"net"
	"regexp"
	"slices"
	"strings"
	"time"

	M "github.com/sagernet/sing/common/metadata"
)

var (
	errDNS      = errors.New("endpoint DNS")
	errBind     = errors.New("socket binding")
	errServer   = errors.New("endpoint connection")
	hostPattern = regexp.MustCompile(`^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$`)
)

func probeHosts(raw string) []string {
	var hosts []string
	for _, h := range strings.Fields(strings.ToLower(strings.ReplaceAll(raw, ",", " "))) {
		if len(h) <= 253 && hostPattern.MatchString(h) && !slices.Contains(hosts, h) {
			hosts = append(hosts, h)
		}
		if len(hosts) == 3 {
			break
		}
	}
	if len(hosts) < 2 {
		return []string{"www.gstatic.com", "www.cloudflare.com"}
	}
	return hosts
}
func retryDelay(n int) int { return [...]int{2, 5, 10, 15, 30}[min(max(n-1, 0), 4)] }

func classify(err error, handshake bool) string {
	var timeout net.Error
	var cert *tls.CertificateVerificationError
	var unknown x509.UnknownAuthorityError
	var header tls.RecordHeaderError
	var alert tls.AlertError
	switch {
	case errors.Is(err, errBind):
		return "bind"
	case errors.Is(err, errDNS):
		return "dns"
	case errors.Is(err, context.DeadlineExceeded) || errors.As(err, &timeout) && timeout.Timeout():
		return "timeout"
	case errors.Is(err, errServer):
		return "server"
	case errors.As(err, &cert) || errors.As(err, &unknown) || errors.As(err, &header) || errors.As(err, &alert):
		return "tls"
	case handshake:
		return "resource"
	default:
		return "server"
	}
}

// Sequential attempts share a single budget. Endpoint failures are common to
// every target, so another target would only consume data.
func checkHosts(ctx context.Context, hosts []string, try func(context.Context, string) string, fallback func(string)) string {
	ctx, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()
	for i, host := range hosts {
		if ctx.Err() != nil {
			return "timeout"
		}
		attempt, stop := context.WithTimeout(ctx, 5*time.Second)
		reason := try(attempt, host)
		stop()
		if reason == "" || reason == "dns" || reason == "bind" || reason == "server" || i == len(hosts)-1 {
			return reason
		}
		fallback(reason)
	}
	return "resource"
}
func probe(ctx context.Context, l *link, host string, elapsed *float64) string {
	c, err := l.proxy.DialContext(ctx, "tcp", M.ParseSocksaddrHostPort(host, 443))
	if err != nil {
		// A proxy can reject a specific target during DialContext. Only a
		// tagged endpoint error proves that another target cannot help.
		return classify(err, true)
	}
	defer c.Close()
	deadline, _ := ctx.Deadline()
	c.SetDeadline(deadline)
	start := time.Now()
	if err = tls.Client(c, &tls.Config{ServerName: host}).HandshakeContext(ctx); err != nil {
		return classify(err, true)
	}
	*elapsed = time.Since(start).Seconds() * 1000
	return ""
}
