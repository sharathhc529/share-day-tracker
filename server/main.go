// Share day tracker: a private, read-only market viewer for your own use.
package main

import (
	"bufio"
	"context"
	"crypto/subtle"
	"embed"
	"encoding/json"
	"io"
	"io/fs"
	"log"
	"net"
	"net/http"
	"os"
	"slices"
	"strings"
	"time"
)

//go:embed web
var web embed.FS

func loadEnv(path string) {
	f, err := os.Open(path)
	if err != nil {
		return
	}
	defer f.Close()
	for sc := bufio.NewScanner(f); sc.Scan(); {
		k, v, ok := strings.Cut(strings.TrimSpace(sc.Text()), "=")
		if ok && !strings.HasPrefix(k, "#") && os.Getenv(k) == "" {
			os.Setenv(strings.TrimSpace(k), strings.Trim(strings.TrimSpace(v), `"'`))
		}
	}
}

func env(k, def string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return def
}

func reply(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	json.NewEncoder(w).Encode(v)
}

func routes(t *Tracker) http.Handler {
	mux := http.NewServeMux()
	site, _ := fs.Sub(web, "web")
	mux.Handle("GET /", http.FileServerFS(site))

	mux.HandleFunc("GET /api/day", func(w http.ResponseWriter, r *http.Request) {
		date := r.URL.Query().Get("date")
		t.mu.Lock()
		current := t.day.Date
		t.mu.Unlock()
		var old *Day
		if date != "" && date != current {
			var err error
			if old, err = t.DayOn(r.Context(), date); err != nil {
				http.Error(w, err.Error(), 404)
				return
			}
		}
		t.mu.Lock()
		defer t.mu.Unlock()
		d := t.day
		if old != nil {
			d = *old
		}
		now := t.now().In(ist)
		days := t.store.List("days")
		slices.Sort(days)
		slices.Reverse(days)
		reply(w, map[string]any{"day": d, "ready": t.ready, "problem": t.problem, "token": t.up.Token != "", "days": days, "symbols": t.symbols,
			"closed": d.Date < now.Format(time.DateOnly) || minuteOf(now) > sessionMinutes})
	})

	mux.HandleFunc("GET /api/search", func(w http.ResponseWriter, r *http.Request) {
		q := strings.ToUpper(strings.TrimSpace(r.URL.Query().Get("q")))
		out := []map[string]string{}
		t.mu.Lock()
		defer t.mu.Unlock()
		if t.inst == nil {
			http.Error(w, "The NSE share list has not been downloaded yet. Try again in a minute.", 503)
			return
		}
		if len(q) >= 2 {
			for _, i := range t.inst {
				if strings.Contains(i.Symbol, q) || strings.Contains(strings.ToUpper(i.Name), q) {
					out = append(out, map[string]string{"symbol": i.Symbol, "name": i.Name})
				}
			}
		}
		slices.SortFunc(out, func(a, b map[string]string) int {
			pa, pb := strings.HasPrefix(a["symbol"], q), strings.HasPrefix(b["symbol"], q)
			if pa != pb {
				if pa {
					return -1
				}
				return 1
			}
			return strings.Compare(a["symbol"], b["symbol"])
		})
		reply(w, out[:min(len(out), 8)])
	})

	mux.HandleFunc("GET /api/rising", func(w http.ResponseWriter, r *http.Request) { reply(w, t.Rising()) })
	mux.HandleFunc("GET /api/picks", func(w http.ResponseWriter, r *http.Request) { reply(w, t.Picks()) })
	mux.HandleFunc("GET /api/since/{symbol}", func(w http.ResponseWriter, r *http.Request) {
		out, err := t.Since(r.Context(), r.PathValue("symbol"), r.URL.Query().Get("from"))
		if err != nil {
			http.Error(w, err.Error(), 502)
			return
		}
		reply(w, out)
	})
	mux.HandleFunc("GET /api/past/{symbol}", func(w http.ResponseWriter, r *http.Request) {
		out, err := t.Past(r.Context(), r.PathValue("symbol"))
		if err != nil {
			http.Error(w, err.Error(), 502)
			return
		}
		reply(w, out)
	})

	change := func(edit func(sym string) (int, string)) http.HandlerFunc {
		return func(w http.ResponseWriter, r *http.Request) {
			t.mu.Lock()
			code, msg := edit(r.PathValue("symbol"))
			if code == 0 {
				if err := t.store.Write("shares.json", t.symbols); err != nil {
					code, msg = 500, "Could not save the share list."
				}
			}
			t.mu.Unlock()
			if code != 0 {
				http.Error(w, msg, code)
				return
			}
			t.Wake()
			w.WriteHeader(204)
		}
	}
	mux.HandleFunc("PUT /api/shares/{symbol}", change(func(s string) (int, string) {
		if _, ok := t.inst[s]; !ok {
			return 404, "That share is not in the NSE list."
		}
		if slices.Contains(t.symbols, s) {
			return 409, "You already follow that share."
		}
		if len(t.symbols) >= maxShares {
			return 409, "You can follow up to 30 shares. Remove one first."
		}
		t.symbols = append(slices.Clone(t.symbols), s)
		return 0, ""
	}))
	mux.HandleFunc("DELETE /api/shares/{symbol}", change(func(s string) (int, string) {
		if len(t.symbols) == 1 && t.symbols[0] == s {
			return 409, "Keep at least one share."
		}
		t.symbols = slices.DeleteFunc(slices.Clone(t.symbols), func(x string) bool { return x == s })
		t.day.Shares = slices.DeleteFunc(slices.Clone(t.day.Shares), func(x *Share) bool { return x.Symbol == s })
		return 0, ""
	}))

	// Saved entries: "logs" is your log, "own" is prices you pasted.
	name := func(w http.ResponseWriter, r *http.Request) (string, bool) {
		k, id := r.PathValue("kind"), r.PathValue("id")
		if (k != "logs" && k != "own") || (id != "" && !safeName.MatchString(id)) {
			http.Error(w, "Not found", 404)
			return "", false
		}
		return k + "/" + id + ".json", true
	}
	mux.HandleFunc("GET /api/docs/{kind}", func(w http.ResponseWriter, r *http.Request) {
		if _, ok := name(w, r); !ok {
			return
		}
		out := map[string]json.RawMessage{}
		for _, id := range t.store.List(r.PathValue("kind")) {
			var v json.RawMessage
			if t.store.Read(r.PathValue("kind")+"/"+id+".json", &v) == nil {
				out[id] = v
			}
		}
		reply(w, out)
	})
	mux.HandleFunc("PUT /api/docs/{kind}/{id}", func(w http.ResponseWriter, r *http.Request) {
		p, ok := name(w, r)
		if !ok {
			return
		}
		b, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 1<<20))
		if err != nil || !json.Valid(b) {
			http.Error(w, "Not valid JSON", 400)
			return
		}
		if err := t.store.Write(p, json.RawMessage(b)); err != nil {
			http.Error(w, "Could not save", 500)
			return
		}
		w.WriteHeader(204)
	})
	mux.HandleFunc("DELETE /api/docs/{kind}/{id}", func(w http.ResponseWriter, r *http.Request) {
		if p, ok := name(w, r); ok {
			if err := t.store.Delete(p); err != nil {
				http.Error(w, "Could not delete", 500)
				return
			}
			w.WriteHeader(204)
		}
	})
	return mux
}

// guard keeps the app private: other websites cannot call it, and it needs a
// password when it is reachable from other devices.
func guard(next http.Handler, local bool, password string) http.Handler {
	next = http.NewCrossOriginProtection().Handler(next)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if local {
			h := r.Host
			if x, _, err := net.SplitHostPort(h); err == nil {
				h = x
			}
			if h != "localhost" && h != "127.0.0.1" && h != "::1" && h != "[::1]" {
				http.Error(w, "Open this app at localhost.", 403)
				return
			}
		}
		if password != "" {
			u, p, _ := r.BasicAuth()
			if subtle.ConstantTimeCompare([]byte(u+"\x00"+p), []byte("me\x00"+password)) != 1 {
				w.Header().Set("WWW-Authenticate", `Basic realm="Share day tracker"`)
				http.Error(w, "Password needed", 401)
				return
			}
		}
		next.ServeHTTP(w, r)
	})
}

func isLocal(listen string) bool {
	h, _, err := net.SplitHostPort(listen)
	if err != nil {
		return false
	}
	ip := net.ParseIP(h)
	return h == "localhost" || (ip != nil && ip.IsLoopback())
}

func main() {
	loadEnv(".env")
	listen, password := env("LISTEN", "127.0.0.1:8080"), os.Getenv("APP_PASSWORD")
	if p := os.Getenv("PORT"); p != "" && os.Getenv("LISTEN") == "" { // set by most web hosts
		listen = "0.0.0.0:" + p
	}
	local := isLocal(listen)
	if !local && password == "" {
		log.Fatal("Set APP_PASSWORD in .env before opening the app to other devices.")
	}
	t := NewTracker(&Upstox{
		Base:           env("UPSTOX_BASE", "https://api.upstox.com"),
		InstrumentsURL: env("UPSTOX_INSTRUMENTS", "https://assets.upstox.com/market-quote/instruments/exchange/NSE.json.gz"),
		Token:          os.Getenv("UPSTOX_TOKEN"),
		HTTP:           &http.Client{Timeout: 20 * time.Second},
	}, &Store{Dir: env("DATA_DIR", "data")})
	go t.Run(context.Background())
	log.Printf("Share day tracker is running. Open http://%s", listen)
	srv := &http.Server{Addr: listen, Handler: guard(routes(t), local, password), ReadHeaderTimeout: 10 * time.Second}
	log.Fatal(srv.ListenAndServe())
}
