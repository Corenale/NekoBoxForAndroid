package libcore

import "context"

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

func NewMultiPathBox(config string, local LocalDNSTransport, assets, cache, selected string, platform MultiPathPlatform) (*BoxInstance, error) {
	ctx := context.WithValue(context.Background(), multiPathKey{}, multiPathConfig{platform, selected})
	return newSingBoxInstanceWithRoutingPathsContext(ctx, config, local, false, true, assets, cache)
}
