package multipath

import (
	"testing"
	"time"
	"unsafe"
)

func BenchmarkTransfer311(b *testing.B) {
	for _, op := range []string{"TCPRead", "TCPWrite", "UDPRead", "UDPWrite", "Parallel", "Activity"} {
		b.Run(op, func(b *testing.B) {
			l := newLink(b.Context(), 0, 1, &counters{})
			socket := &mockSocket{p: &mockProxy{}}
			o, _ := l.track(socket, true)
			attach311(l)
			c := stream{socket, o}
			u := packets{socket, o}
			data := make([]byte, 1200)
			b.ReportAllocs()
			b.ReportMetric(float64(unsafe.Sizeof(*o)), "B/lease")
			switch op {
			case "TCPRead":
				for b.Loop() {
					c.Read(data)
				}
			case "TCPWrite":
				for b.Loop() {
					c.Write(data)
				}
			case "UDPRead":
				for b.Loop() {
					u.ReadFrom(data)
				}
			case "UDPWrite":
				for b.Loop() {
					u.WriteTo(data, nil)
				}
			case "Parallel":
				b.RunParallel(func(pb *testing.PB) {
					for pb.Next() {
						c.Write(data)
					}
				})
			case "Activity":
				for b.Loop() {
					l.sampleUsage(time.Now())
				}
			}
		})
	}
}
