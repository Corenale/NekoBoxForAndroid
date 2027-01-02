package libcore

import (
	"context"
	"libcore/multipath"
	"time"
)

type MultiPathSignal struct{ inner *multipath.Signals }

func NewMultiPathSignal(startup, recovery int32) *MultiPathSignal {
	return &MultiPathSignal{multipath.NewSignals(time.Duration(startup)*time.Second, time.Duration(recovery)*time.Second)}
}
func (s *MultiPathSignal) NotifyChange()    { s.inner.Notify() }
func (s *MultiPathSignal) Shutdown()        { s.inner.Stop() }
func (s *MultiPathSignal) Snapshot() string { return s.inner.Snapshot() }

type sessionPlatform struct {
	MultiPathPlatform
	signal *MultiPathSignal
}

func (p sessionPlatform) Signals() *multipath.Signals { return p.signal.inner }

// MultiPathPlatform is supplied only by the running Android VPN instance.
type MultiPathPlatform interface {
	ProbeHosts() string
	Preferred() int32
	WifiRoute(generation int64) string
	Generation(channel int32) int64
	BindTransport(fd, channel int32, generation int64) error
	ResolveEndpoint(host string, channel int32, generation int64) (string, error)
	Report(channel int32, generation int64, state string, active, up, down int64)
}
type multiPathKey struct{}
type multiPathConfig struct {
	platform MultiPathPlatform
	selected string
}

func NewMultiPathBox(config string, local LocalDNSTransport, assets, cache, selected string, platform MultiPathPlatform, signal *MultiPathSignal) (*BoxInstance, error) {
	ctx := context.WithValue(context.Background(), multiPathKey{}, multiPathConfig{sessionPlatform{platform, signal}, selected})
	return newSingBoxInstanceWithRoutingPathsContext(ctx, config, local, false, true, assets, cache)
}

func (s *MultiPathSignal) ConfigureBalance(strategy, preset, wifi, interval, minimum int32) {
	s.inner.ConfigureBalance(strategy, preset, wifi, interval, minimum)
}
func (s *MultiPathSignal) BalanceSnapshot() string { return s.inner.BalanceSnapshot() }

func (s *MultiPathSignal) InvalidateWifiMetrics() { s.inner.InvalidateWifiMetrics() }

func (s *MultiPathSignal) ResourceSnapshot() string { return s.inner.ResourceSnapshot() }

func (s *MultiPathSignal) ConfigureSmart(flags, preference int32) {
	s.inner.ConfigureSmart(flags, preference)
}

func (s *MultiPathSignal) ConfigureLimiter(raw string) { s.inner.ConfigureLimiter(raw) }
