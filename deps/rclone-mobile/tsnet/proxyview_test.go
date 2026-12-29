package tsnet

import (
	"net/netip"
	"testing"
	"time"
)

func TestStatusFailureSnapshot(t *testing.T) {
	t0 := time.Unix(1_700_000_000, 0)
	good := routeCache{
		at: t0, running: true, state: "Running", exit: true,
		prefixes: []netip.Prefix{netip.MustParsePrefix("100.64.0.0/10")},
	}
	empty := func(at time.Time) routeCache {
		return routeCache{at: at, state: "StatusError"}
	}

	// Transient failures keep the last good snapshot, re-stamped, with
	// staleSince pinned to when Status last answered.
	prev := good
	for i := 1; i <= maxStatusFailures; i++ {
		now := t0.Add(time.Duration(i) * routeCacheTTL)
		got := statusFailureSnapshot(prev, empty(now), now)
		if !got.running || !got.exit || len(got.prefixes) != 1 {
			t.Fatalf("failure %d: snapshot not kept: %+v", i, got)
		}
		if !got.at.Equal(now) || !got.staleSince.Equal(t0) || got.failures != i {
			t.Fatalf("failure %d: stamps at=%v staleSince=%v failures=%d", i, got.at, got.staleSince, got.failures)
		}
		prev = got
	}

	// Past the threshold the snapshot clears to the StatusError view.
	now := t0.Add((maxStatusFailures + 1) * routeCacheTTL)
	got := statusFailureSnapshot(prev, empty(now), now)
	if got.running || got.exit || len(got.prefixes) != 0 || got.state != "StatusError" {
		t.Fatalf("past threshold: snapshot not cleared: %+v", got)
	}
	if got.failures != maxStatusFailures+1 {
		t.Fatalf("past threshold: failures=%d", got.failures)
	}

	// Nothing worth keeping (never answered / stopped): clear at once.
	for _, prev := range []routeCache{{}, {at: t0, state: "Stopped"}} {
		got := statusFailureSnapshot(prev, empty(now), now)
		if got.state != "StatusError" || got.failures != 1 {
			t.Fatalf("prev %+v: got %+v", prev, got)
		}
	}
}

func TestClearRouteCacheDropsSnapshot(t *testing.T) {
	cacheMu.Lock()
	cache = routeCache{at: time.Now(), running: true, state: "Running", exit: true, failures: 3,
		prefixes: []netip.Prefix{netip.MustParsePrefix("0.0.0.0/0")}}
	gen := cacheGen
	cacheMu.Unlock()

	clearRouteCache()

	cacheMu.Lock()
	defer cacheMu.Unlock()
	if cache.running || cache.exit || len(cache.prefixes) != 0 || cache.failures != 0 || cache.state != "Stopped" {
		t.Fatalf("snapshot not cleared: %+v", cache)
	}
	if cacheGen != gen+1 {
		t.Fatalf("generation not bumped: %d -> %d", gen, cacheGen)
	}
}
