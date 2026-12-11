package clashapi

import (
	"bytes"
	"context"
	"net/http"
	"runtime"
	"runtime/debug"
	"runtime/metrics"
	"time"

	"github.com/sagernet/sing/common/json"
	"github.com/sagernet/ws"

	"github.com/go-chi/chi/v5"
	"github.com/go-chi/chi/v5/middleware"
	"github.com/go-chi/render"
)

// API created by Clash.Meta

func (s *Server) setupMetaAPI(r chi.Router) {
	if s.logDebug {
		r := chi.NewRouter()
		r.Put("/gc", func(w http.ResponseWriter, r *http.Request) {
			debug.FreeOSMemory()
		})
		r.Mount("/", middleware.Profiler())
	}
	r.Get("/memory", memory(s.ctx))
	r.Mount("/group", groupRouter(s))
	r.Mount("/groups", groupRouter(s))
	r.Mount("/upgrade", upgradeRouter(s))
}

type Memory struct {
	Inuse   uint64 `json:"inuse"`
	OSLimit uint64 `json:"oslimit"` // maybe we need it in the future
}

func inuseMemory() uint64 {
	// WHY: runtime.ReadMemStats triggers a Stop-The-World pause on every call.
	// runtime/metrics reads the equivalent heap/stack counters without STW.
	samples := [4]metrics.Sample{
		{Name: "/memory/classes/heap/stacks:bytes"},
		{Name: "/memory/classes/heap/objects:bytes"},
		{Name: "/memory/classes/heap/unused:bytes"},
		{Name: "/memory/classes/heap/free:bytes"},
	}
	metrics.Read(samples[:])
	var total uint64
	for _, sample := range samples {
		if sample.Value.Kind() != metrics.KindUint64 {
			var memStats runtime.MemStats
			runtime.ReadMemStats(&memStats)
			used := memStats.StackInuse + memStats.HeapInuse
			if memStats.HeapIdle > memStats.HeapReleased {
				used += memStats.HeapIdle - memStats.HeapReleased
			}
			return used
		}
		total += sample.Value.Uint64()
	}
	return total
}

func memory(ctx context.Context) func(w http.ResponseWriter, r *http.Request) {
	return func(w http.ResponseWriter, r *http.Request) {
		var (
			wsWriter   *wsConnWriter
			clientDone <-chan struct{}
		)
		if isWebSocketUpgrade(r) {
			conn, _, _, err := ws.UpgradeHTTP(r, w)
			if err != nil {
				return
			}
			defer conn.Close()
			wsWriter = newWSConnWriter(conn)
			clientDone = monitorWebSocketClient(wsWriter)
		}

		if wsWriter == nil {
			w.Header().Set("Content-Type", "application/json")
			render.Status(r, http.StatusOK)
		}

		tick := time.NewTicker(time.Second)
		defer tick.Stop()
		buf := &bytes.Buffer{}
		var err error
		first := true
		for {
			select {
			case <-ctx.Done():
				return
			case <-r.Context().Done():
				return
			case <-clientDone:
				return
			case <-tick.C:
			}
			buf.Reset()

			inuse := inuseMemory()

			// make chat.js begin with zero
			// this is shit var,but we need output 0 for first time
			if first {
				first = false
				inuse = 0
			}
			if err := json.NewEncoder(buf).Encode(Memory{
				Inuse:   inuse,
				OSLimit: 0,
			}); err != nil {
				break
			}
			if wsWriter == nil {
				_, err = w.Write(buf.Bytes())
				if flusher, ok := w.(http.Flusher); ok {
					flusher.Flush()
				}
			} else {
				err = writeWebSocketServerText(wsWriter, buf.Bytes())
			}
			if err != nil {
				break
			}
		}
	}
}
