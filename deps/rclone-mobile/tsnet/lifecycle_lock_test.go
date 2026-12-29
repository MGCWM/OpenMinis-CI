package tsnet

import (
	"context"
	"testing"
	"time"
)

// Audit leftover pool: Start/Stop held mu across their blocking work, and
// Dial takes mu on every connection, so dials queued behind a node start
// or teardown. Lifecycle work now serializes on lifeMu; Dial must not wait
// on it.
func TestDialDoesNotWaitOnLifecycleLock(t *testing.T) {
	mu.Lock()
	running := srv != nil
	mu.Unlock()
	if running {
		t.Skip("a node is running in this test process")
	}
	lifeMu.Lock()
	defer lifeMu.Unlock()
	done := make(chan error, 1)
	go func() {
		_, err := Dial(context.Background(), "tcp", "100.64.0.1:22")
		done <- err
	}()
	select {
	case err := <-done:
		if err == nil {
			t.Fatal("Dial with no node succeeded")
		}
	case <-time.After(2 * time.Second):
		t.Fatal("Dial blocked behind the lifecycle lock")
	}
}
