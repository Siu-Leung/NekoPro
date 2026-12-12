package libcore

import (
	"sync"
	"testing"
)

func TestSpeedTestSessionNilGetResultSafe(t *testing.T) {
	var s *SpeedTestSession
	res := s.GetResult()
	if res == nil {
		t.Fatalf("expected non-nil SpeedTestResult from nil SpeedTestSession")
	}
}

func TestBoxInstanceSleepWakeCloseRaceFree(t *testing.T) {
	b := &BoxInstance{state: boxStateStarted}
	var wg sync.WaitGroup
	wg.Add(3)
	go func() {
		defer wg.Done()
		b.Sleep()
	}()
	go func() {
		defer wg.Done()
		b.Wake()
	}()
	go func() {
		defer wg.Done()
		_ = b.Close()
	}()
	wg.Wait()
}
