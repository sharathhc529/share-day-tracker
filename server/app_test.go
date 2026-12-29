package main

import (
	"compress/gzip"
	"context"
	"encoding/json"
	"fmt"
	"math"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

// fakeUpstox trades on 23 and 24 Dec 2026 and is closed on other days.
func fakeUpstox(t *testing.T, now func() time.Time, code int, wantToken string) (*Upstox, func()) {
	mux := http.NewServeMux()
	base := map[string]float64{"A1": 2920, "B2": 1400}
	price := func(id string, m int) float64 {
		return math.Round(base[id]*(1+.004*math.Sin(float64(m)/23)+float64(m)*.00002)*20) / 20
	}
	id := func(key string) string { return strings.TrimPrefix(key, "NSE_EQ|") }
	min := func(id, date string, last int) [][]any {
		out := [][]any{}
		for m := last; m >= 0; m-- { // newest first, like Upstox
			d, _ := time.ParseInLocation(time.DateOnly, date, ist)
			o, c := price(id, m-1), price(id, m)
			out = append(out, []any{d.Add(time.Duration(555+m) * time.Minute).Format(time.RFC3339), o, max(o, c) + 1, min64(o, c) - 1, c, 1000 + m, 0})
		}
		return out
	}
	send := func(w http.ResponseWriter, r *http.Request, c any) {
		if wantToken != "" && r.Header.Get("Authorization") != "Bearer "+wantToken {
			t.Errorf("token not sent for %s", r.URL)
		}
		if code != 200 {
			http.Error(w, "no", code)
			return
		}
		json.NewEncoder(w).Encode(map[string]any{"status": "success", "data": c})
	}
	mux.HandleFunc("GET /v3/historical-candle/intraday/{key}/minutes/1", func(w http.ResponseWriter, r *http.Request) {
		n, c := now().In(ist), [][]any{}
		if d := n.Format(time.DateOnly); d == "2026-12-24" && minuteOf(n) > 0 {
			c = min(id(r.PathValue("key")), d, int(math.Min(374, float64(minuteOf(n)-1))))
		}
		send(w, r, map[string]any{"candles": c})
	})
	mux.HandleFunc("GET /v3/historical-candle/{key}/{unit}/1/{to}/{from}", func(w http.ResponseWriter, r *http.Request) {
		c, k := [][]any{}, id(r.PathValue("key"))
		for _, d := range []string{"2026-12-24", "2026-12-23"} {
			if d > r.PathValue("to") || d < r.PathValue("from") {
				continue
			}
			if r.PathValue("unit") == "days" {
				c = append(c, []any{d + "T00:00:00+05:30", 1.0, 1.0, 1.0, base[k] * .99, 5, 0})
			} else {
				c = append(c, min(k, d, 374)...)
			}
		}
		send(w, r, map[string]any{"candles": c})
	})
	mux.HandleFunc("GET /v2/market-quote/quotes", func(w http.ResponseWriter, r *http.Request) {
		out := map[string]any{}
		for _, k := range strings.Split(r.URL.Query().Get("instrument_key"), ",") {
			p := price(id(k), minuteOf(now()))
			var b, s []map[string]any
			for i := 1; i <= 5; i++ {
				b = append(b, map[string]any{"quantity": 100 * i, "price": p - float64(i), "orders": i})
				s = append(s, map[string]any{"quantity": 90 * i, "price": p + float64(i), "orders": i})
			}
			out["NSE_EQ:"+id(k)] = map[string]any{"instrument_token": k, "last_price": p, "total_buy_quantity": 51234.0, "total_sell_quantity": 40321.0, "depth": map[string]any{"buy": b, "sell": s}}
		}
		send(w, r, out)
	})
	mux.HandleFunc("GET /nse.gz", func(w http.ResponseWriter, r *http.Request) {
		z := gzip.NewWriter(w)
		fmt.Fprint(z, `[{"segment":"NSE_EQ","instrument_type":"EQ","instrument_key":"NSE_EQ|A1","trading_symbol":"BOSCHLTD","name":"BOSCH LIMITED"},{"segment":"NSE_EQ","instrument_type":"EQ","instrument_key":"NSE_EQ|B2","trading_symbol":"RELIANCE","name":"RELIANCE INDUSTRIES LTD"},{"segment":"NSE_FO","instrument_type":"FUT","instrument_key":"x","trading_symbol":"BOSCHLTD FUT","name":"x"}]`)
		z.Close()
	})
	srv := httptest.NewServer(mux)
	return &Upstox{Base: srv.URL, InstrumentsURL: srv.URL + "/nse.gz", Token: wantToken, HTTP: srv.Client()}, srv.Close
}

func min64(a, b float64) float64 { return math.Min(a, b) }

func setup(t *testing.T, at string, code int, token string) *Tracker {
	when, err := time.ParseInLocation("2006-01-02 15:04", at, ist)
	if err != nil {
		t.Fatal(err)
	}
	now := func() time.Time { return when }
	u, stop := fakeUpstox(t, now, code, token)
	t.Cleanup(stop)
	tr := NewTracker(u, &Store{Dir: t.TempDir()})
	tr.now, tr.symbols = now, []string{"BOSCHLTD", "RELIANCE"}
	tr.Refresh(context.Background())
	return tr
}

func TestHolidayShowsLastTradingDay(t *testing.T) {
	tr := setup(t, "2026-12-26 10:49", 200, "")
	if tr.problem != "" || tr.day.Date != "2026-12-24" || len(tr.day.Shares) != 2 {
		t.Fatalf("got %q %s %d", tr.problem, tr.day.Date, len(tr.day.Shares))
	}
	s := tr.day.Shares[0]
	if len(s.Price) != 375 || math.Abs(s.Prev-2920*.99) > .01 {
		t.Fatalf("minutes %d, previous close %v", len(s.Price), s.Prev)
	}
	for i := range s.Price {
		if v := s.Buy[i] + s.Sell[i]; v != float64(1000+i) {
			t.Fatalf("minute %d: estimate adds to %v, traded %d", i, v, 1000+i)
		}
	}
}

func TestLiveSessionAddsOrders(t *testing.T) {
	tr := setup(t, "2026-12-24 11:15", 200, "tok")
	if n := len(tr.day.Shares[0].Price); n != 120 {
		t.Fatalf("minutes %d", n)
	}
	tr.Quotes(context.Background())
	s := tr.day.Shares[0]
	if len(s.Price) != 121 || s.WaitB[120] != 51234 || len(s.Bids) != 5 {
		t.Fatalf("quote not added: %d %v", len(s.Price), s.WaitB)
	}
	tr.Refresh(context.Background()) // must not lose the order quantities
	if s = tr.day.Shares[0]; len(s.Price) != 121 || s.WaitB[120] != 51234 {
		t.Fatal("refresh lost the quote")
	}
}

func TestAnyDate(t *testing.T) {
	tr := setup(t, "2026-12-26 10:49", 200, "")
	if d, err := tr.DayOn(context.Background(), "2026-12-23"); err != nil || len(d.Shares) != 2 || len(d.Shares[0].Price) != 375 {
		t.Fatal(d, err)
	}
	if _, err := tr.DayOn(context.Background(), "2026-12-25"); err == nil {
		t.Fatal("a holiday should be refused")
	}
	if _, err := tr.DayOn(context.Background(), "../x"); err == nil {
		t.Fatal("bad date accepted")
	}
	if l, err := tr.Since(context.Background(), "BOSCHLTD", "2026-12-23"); err != nil || len(l) != 2 || l[0].Date != "2026-12-23" {
		t.Fatal(l, err)
	}
}

func TestPicks(t *testing.T) {
	var c []Candle
	for i, p := range []float64{100, 110, 99, 105} {
		c = append(c, Candle{At: time.Date(2026, 12, 21+i, 0, 0, 0, 0, ist), Close: p, Volume: 1e7})
	}
	p := measure(c)
	if math.Abs(p.Fall-10) > .001 || math.Abs(p.Change-5) > .001 || math.Abs(p.Value-103.5) > .001 || math.Abs(p.Move-(10+10+600.0/99)/3) > .001 {
		t.Fatalf("%+v", p)
	}
	tr := setup(t, "2026-12-26 10:49", 401, "")
	tr.inst, tr.pause = map[string]Instrument{}, 0
	for _, s := range strings.Fields(large) {
		tr.inst[s] = Instrument{Symbol: s, Key: "NSE_EQ|A1"}
	}
	if d := tr.picksDay().Format(time.DateOnly); d != "2026-12-25" {
		t.Fatal(d)
	}
	tr.Picks()
	for i := 0; i < 100; i++ {
		time.Sleep(20 * time.Millisecond)
		if x := tr.Picks(); x["state"] == "stopped" {
			if x["problem"] != errNeedsToken.Error() || x["done"].(int) != 4 {
				t.Fatal(x)
			}
			return
		}
	}
	t.Fatal("the check did not stop after repeated refusals")
}

func TestRising(t *testing.T) {
	at := time.Date(2026, 12, 24, 9, 15, 0, 0, ist)
	r := measureRise(Instrument{Symbol: "X"}, []Candle{{at, 100, 101, 99, 100, 10}, {at.Add(3 * time.Minute), 102, 102, 102, 102, 30}})
	if fmt.Sprint(r.Prices) != "[100 100 100 102]" || r.Average != 101.5 || r.Minute != 3 {
		t.Fatal(r)
	}
	wait := func(tr *Tracker) map[string]any {
		tr.inst, tr.pause = map[string]Instrument{}, 0
		for _, s := range strings.Fields(large) {
			tr.inst[s] = Instrument{Symbol: s, Key: "NSE_EQ|A1"}
		}
		tr.Rising()
		for i := 0; i < 200; i++ {
			time.Sleep(20 * time.Millisecond)
			if x := tr.Rising(); x["state"] != "loading" {
				return x
			}
		}
		t.Fatal("still running")
		return nil
	}
	if x := wait(setup(t, "2026-12-24 12:40", 200, "")); x["state"] != "ready" || len(x["items"].([]Rise)) < 150 || len(x["items"].([]Rise)[0].Prices) != 61 || x["live"] != true {
		t.Fatal(x["state"], x["problem"])
	}
	if x := wait(setup(t, "2026-12-25 12:40", 200, "")); x["off"] != true {
		t.Fatal(x)
	}
	if x := wait(setup(t, "2026-12-24 12:40", 401, "")); x["problem"] != errNeedsToken.Error() {
		t.Fatal(x)
	}
}

func TestPastDays(t *testing.T) {
	d, err := setup(t, "2026-12-26 10:49", 200, "").Past(context.Background(), "BOSCHLTD")
	if err != nil || len(d) != 1 || d[0].Date != "2026-12-24" || len(d[0].Share.Price) != 375 {
		t.Fatal(err, len(d))
	}
}

func TestRefusedWithoutToken(t *testing.T) {
	if tr := setup(t, "2026-12-26 10:49", 401, ""); tr.problem != errNeedsToken.Error() || !tr.ready {
		t.Fatal(tr.problem)
	}
	if tr := setup(t, "2026-12-26 10:49", 401, "old"); tr.problem != errBadToken.Error() {
		t.Fatal(tr.problem)
	}
}

func TestSharesAndGaps(t *testing.T) {
	d := time.Date(2026, 12, 24, 9, 17, 0, 0, ist)
	s := makeShare(Instrument{Symbol: "X"}, 90, []Candle{{d, 100, 102, 98, 101, 10}, {d.Add(3 * time.Minute), 103, 104, 102, 102, 8}})
	if fmt.Sprint(s.Price) != "[100 100 101 101 101 102]" || s.Sell[5] != 8 {
		t.Fatal(s.Price, s.Sell)
	}
}

func TestRoutes(t *testing.T) {
	tr := setup(t, "2026-12-26 10:49", 200, "")
	do := func(h http.Handler, m, p, body string, edit func(*http.Request)) int {
		r := httptest.NewRequest(m, "http://localhost:8080"+p, strings.NewReader(body))
		if edit != nil {
			edit(r)
		}
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		return w.Code
	}
	h := guard(routes(tr), true, "")
	other := func(r *http.Request) { r.Header.Set("Origin", "https://evil.example") }
	for _, c := range []struct {
		m, p, b string
		e       func(*http.Request)
		want    int
	}{
		{"GET", "/", "", nil, 200}, {"GET", "/api/day", "", nil, 200}, {"GET", "/api/day?date=2026-12-23", "", nil, 200}, {"GET", "/api/day?date=2026-12-24", "", nil, 200},
		{"GET", "/api/day?date=..%2Fshares", "", nil, 404}, {"PUT", "/api/docs/logs/a1", `{"p":1}`, nil, 204},
		{"PUT", "/api/docs/logs/a..b", `{}`, nil, 404}, {"PUT", "/api/docs/days/x", `{}`, nil, 404},
		{"PUT", "/api/docs/logs/a2", `{}`, other, 403}, {"GET", "/api/day", "", func(r *http.Request) { r.Host = "evil.example" }, 403},
		{"DELETE", "/api/docs/logs/a1", "", nil, 204}, {"PUT", "/api/shares/NOPE", "", nil, 404},
		{"DELETE", "/api/shares/RELIANCE", "", nil, 204}, {"DELETE", "/api/shares/BOSCHLTD", "", nil, 409},
	} {
		if got := do(h, c.m, c.p, c.b, c.e); got != c.want {
			t.Errorf("%s %s: got %d, want %d", c.m, c.p, got, c.want)
		}
	}
	p := guard(routes(tr), false, "pw")
	if do(p, "GET", "/api/day", "", nil) != 401 || do(p, "GET", "/api/day", "", func(r *http.Request) { r.SetBasicAuth("me", "pw") }) != 200 {
		t.Error("password check")
	}
}
