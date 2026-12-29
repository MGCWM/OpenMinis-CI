package nethub

import (
	"io"
	"net"
	"os"
	"path/filepath"
	"testing"
	"time"
)

// Audit leftover pool, network group: half-close truncation, unbounded DNS
// goroutines, xmap port reuse.

type noHalfClose struct{ net.Conn }

func TestPipeHalfCloseWithoutCloseWriteStillDrainsResponse(t *testing.T) {
	// client -> [a ==pipe== b] -> server, with CloseWrite hidden on both
	// relay ends. The client half-closes after its request; the response
	// must still arrive whole instead of the relay closing b on the spot.
	lnA, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer lnA.Close()
	lnB, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer lnB.Close()

	go func() {
		server, err := lnB.Accept()
		if err != nil {
			return
		}
		defer server.Close()
		buf := make([]byte, 4)
		io.ReadFull(server, buf) // "ping"
		time.Sleep(100 * time.Millisecond)
		server.Write([]byte("pong-response"))
	}()
	b, err := net.Dial("tcp4", lnB.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer b.Close()
	client, err := net.Dial("tcp4", lnA.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()
	a, err := lnA.Accept()
	if err != nil {
		t.Fatal(err)
	}
	defer a.Close()
	go func() { // as the handlers do: pipe, then close both ends
		pipe(noHalfClose{a}, noHalfClose{b})
		a.Close()
		b.Close()
	}()

	client.SetDeadline(time.Now().Add(5 * time.Second))
	if _, err := client.Write([]byte("ping")); err != nil {
		t.Fatal(err)
	}
	if err := client.(*net.TCPConn).CloseWrite(); err != nil {
		t.Fatal(err)
	}
	got, err := io.ReadAll(client)
	if err != nil {
		t.Fatal(err)
	}
	if string(got) != "pong-response" {
		t.Fatalf("response truncated: %q", got)
	}
}

func TestPipeGraceExpiryClosesBoth(t *testing.T) {
	old := pipeGrace
	pipeGrace = 200 * time.Millisecond
	defer func() { pipeGrace = old }()

	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	client, err := net.Dial("tcp4", ln.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()
	a, err := ln.Accept()
	if err != nil {
		t.Fatal(err)
	}
	defer a.Close()
	// b never sends and never closes: the grace expiry must end the relay.
	_, b := net.Pipe()
	done := make(chan struct{})
	go func() { pipe(noHalfClose{a}, b); close(done) }()
	client.(*net.TCPConn).CloseWrite()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("pipe did not end after the grace period")
	}
}

func TestTryDNSBoundsInFlight(t *testing.T) {
	h := New(newFake(), nil)
	var releases []func()
	for i := 0; i < maxDNSInFlight; i++ {
		release, ok := h.tryDNS()
		if !ok {
			t.Fatalf("claim %d refused below the bound", i)
		}
		releases = append(releases, release)
	}
	if _, ok := h.tryDNS(); ok {
		t.Fatal("claim above the bound accepted")
	}
	releases[0]()
	release, ok := h.tryDNS()
	if !ok {
		t.Fatal("claim after a release refused")
	}
	release()
	for _, r := range releases[1:] {
		r()
	}
}

func TestXMapDestinationIgnoresStaleFileFromReusedPort(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "45678")
	os.WriteFile(path, []byte("dst 1.1.1.1 80\n"), 0o600)
	old := time.Now().Add(-10 * time.Second)
	os.Chtimes(path, old, old)

	x := &XMap{dir: dir}
	c, _ := net.Pipe()
	defer c.Close()
	go func() {
		time.Sleep(150 * time.Millisecond)
		os.WriteFile(path, []byte("dst 2.2.2.2 443\n"), 0o600)
	}()
	dest, err := x.destination(c, 45678, time.Now())
	if err != nil {
		t.Fatal(err)
	}
	if dest.addr != "2.2.2.2:443" {
		t.Fatalf("routed to the stale destination %s", dest.addr)
	}
}

func TestXMapDestinationClaimedByOneHandlerOnly(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "45679")
	os.WriteFile(path, []byte("dst 1.1.1.1 80\n"), 0o600)
	x := &XMap{dir: dir}
	results := make(chan string, 2)
	for i := 0; i < 2; i++ {
		c, _ := net.Pipe()
		defer c.Close()
		go func() {
			dest, err := x.destination(c, 45679, time.Now())
			if err != nil {
				results <- "err: " + err.Error()
				return
			}
			results <- dest.addr
		}()
	}
	time.Sleep(200 * time.Millisecond)
	os.WriteFile(path, []byte("dst 2.2.2.2 443\n"), 0o600)
	got := map[string]bool{<-results: true, <-results: true}
	if !got["1.1.1.1:80"] || !got["2.2.2.2:443"] {
		t.Fatalf("handlers took %v, want one destination each", got)
	}
}

func TestXMapUDPSessionCurrentDetectsPortReuse(t *testing.T) {
	// Unit level (no datagrams): a session keyed by port must stop being
	// current when its destination file is rewritten for a new owner or
	// removed when the guest socket closes.
	dir := t.TempDir()
	path := filepath.Join(dir, "u45680")
	os.WriteFile(path, []byte("dst 127.0.0.1 1111\n"), 0o600)
	info, _ := os.Stat(path)
	x := &XMap{hub: New(newFake(), nil), dir: dir, sessions: map[int]*xudpSession{}}
	_, conn := net.Pipe()
	s := &xudpSession{x: x, port: 45680, dest: xmapDest{addr: "127.0.0.1:1111"},
		conn: conn, fileMod: info.ModTime(), fileSize: info.Size()}
	x.sessions[45680] = s
	if !x.sessionCurrent(s) {
		t.Fatal("unchanged file: session not current")
	}

	// Rewritten naming the same destination: re-stamped, still current.
	os.WriteFile(path, []byte("dst 127.0.0.1 1111\nid x1\n"), 0o600)
	s.dest.clientID = "x1"
	if !x.sessionCurrent(s) {
		t.Fatal("same destination rewritten: session not current")
	}

	// Rewritten for a new owner (port reused / re-connected): evicted.
	os.WriteFile(path, []byte("dst 127.0.0.1 2222\n"), 0o600)
	future := time.Now().Add(time.Second)
	os.Chtimes(path, future, future)
	if x.sessionCurrent(s) {
		t.Fatal("destination changed: session still current")
	}
	if !s.closed.Load() || x.sessions[45680] != nil {
		t.Fatal("stale session not evicted/closed")
	}

	// File gone (socket closed): evicted too.
	_, conn2 := net.Pipe()
	s2 := &xudpSession{x: x, port: 45680, dest: xmapDest{addr: "127.0.0.1:2222"}, conn: conn2}
	x.sessions[45680] = s2
	os.Remove(path)
	if x.sessionCurrent(s2) {
		t.Fatal("file gone: session still current")
	}
	if !s2.closed.Load() || x.sessions[45680] != nil {
		t.Fatal("orphaned session not evicted/closed")
	}
}

func TestXMapUDPReadErrorEvictsSession(t *testing.T) {
	x := &XMap{hub: New(newFake(), nil), dir: t.TempDir(), sessions: map[int]*xudpSession{}}
	peer, conn := net.Pipe()
	s := &xudpSession{x: x, port: 45681, dest: xmapDest{addr: "127.0.0.1:1111"}, conn: conn}
	x.sessions[45681] = s
	x.ucount().active.Add(1)
	done := make(chan struct{})
	go func() { s.readBack(nil); close(done) }()
	peer.Close() // destination conn read now errors
	<-done
	if x.sessions[45681] != nil || !s.closed.Load() {
		t.Fatal("session left mapped after read error (zombie)")
	}
	if got := x.ucount().active.Load(); got != 0 {
		t.Fatalf("active=%d, want 0", got)
	}
}
