package nethub

import (
	"net"
	"testing"
	"time"
)

// A flow whose read side died must leave the table so the next datagram
// re-dials, and dropping it twice (or after a replacement took its slot)
// must not decrement the counter twice or evict the replacement.
func TestDropFlowIdentity(t *testing.T) {
	h := &Hub{}
	a := &udpAssoc{h: h, flows: map[string]*udpFlow{}}
	mk := func(dst string) *udpFlow {
		c1, c2 := net.Pipe()
		t.Cleanup(func() { c1.Close(); c2.Close() })
		return &udpFlow{dst: dst, conn: c1}
	}

	old := mk("8.8.8.8:53")
	a.flows[old.dst] = old
	h.udp.flows.Add(1)
	a.dropFlow(old)
	if _, ok := a.flows[old.dst]; ok {
		t.Fatal("dropped flow still in table")
	}
	if got := h.udp.flows.Load(); got != 0 {
		t.Fatalf("flows counter = %d, want 0", got)
	}
	a.dropFlow(old) // second drop: no-op
	if got := h.udp.flows.Load(); got != 0 {
		t.Fatalf("after double drop flows counter = %d, want 0", got)
	}

	// A replacement in the same slot survives the old flow's late exit.
	repl := mk(old.dst)
	a.flows[repl.dst] = repl
	h.udp.flows.Add(1)
	a.dropFlow(old)
	if a.flows[repl.dst] != repl {
		t.Fatal("replacement flow evicted by old flow drop")
	}
	if got := h.udp.flows.Load(); got != 1 {
		t.Fatalf("flows counter = %d, want 1", got)
	}
}

// readFlow exiting on a read error removes its flow from the table.
func TestReadFlowErrorDropsFlow(t *testing.T) {
	h := &Hub{}
	a := &udpAssoc{h: h, flows: map[string]*udpFlow{}}
	c1, c2 := net.Pipe()
	f := &udpFlow{dst: "1.1.1.1:53", header: []byte{0, 0, 0, 1, 1, 1, 1, 1, 0, 53}, conn: c1}
	a.flows[f.dst] = f
	h.udp.flows.Add(1)

	done := make(chan struct{})
	go func() { a.readFlow(f); close(done) }()
	c2.Close() // peer gone: Read errors
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("readFlow did not exit after read error")
	}
	if _, ok := a.flows[f.dst]; ok {
		t.Fatal("flow still in table after read error")
	}
	if got := h.udp.flows.Load(); got != 0 {
		t.Fatalf("flows counter = %d, want 0", got)
	}
}
