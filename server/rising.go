package main

import (
	"context"
	"sort"
	"strings"
	"time"
)

const riseEvery = 5 * time.Minute

// Rise is one share's newest hour of prices. The page grades it.
type Rise struct {
	Symbol  string    `json:"s"`
	Name    string    `json:"n"`
	Minute  int       `json:"m"`
	Open    float64   `json:"o"`
	Average float64   `json:"vw"` // average traded price today
	Prices  []float64 `json:"c"`
}

type rising struct {
	Date        string `json:"date"`
	Final       bool   `json:"final"`
	Items       []Rise `json:"items"`
	loaded      bool
	running     bool
	done, total int
	problem     string
	off         string // a weekday with no trading
	last        time.Time
}

func measureRise(i Instrument, c []Candle) Rise {
	r := Rise{Symbol: i.Symbol, Name: i.Name, Open: c[0].Open, Minute: minuteOf(c[len(c)-1].At)}
	value, volume := 0.0, 0.0
	k := minuteOf(c[0].At)
	for n, x := range c {
		for m := minuteOf(x.At); k < m; k++ { // minutes with no trades
			r.Prices = append(r.Prices, c[n-1].Close)
		}
		r.Prices = append(r.Prices, x.Close)
		k++
		value, volume = value+x.Close*x.Volume, volume+x.Volume
	}
	if volume > 0 {
		r.Average = value / volume
	}
	r.Prices = r.Prices[max(0, len(r.Prices)-61):]
	return r
}

// Rising returns the newest check and starts another when it is due.
func (t *Tracker) Rising() map[string]any {
	now := t.now().In(ist)
	date, m := now.Format(time.DateOnly), minuteOf(now)
	t.mu.Lock()
	defer t.mu.Unlock()
	r := &t.rising
	if !r.loaded {
		r.loaded = true
		_ = t.store.Read("rising.json", r)
	}
	day := now.Weekday() != time.Saturday && now.Weekday() != time.Sunday && m >= 6
	live := day && m <= sessionMinutes
	gap := riseEvery
	if r.problem != "" {
		gap = time.Minute
	} else if r.off == date {
		gap = 30 * time.Minute
	}
	due := (live || day && !(r.Date == date && r.Final)) && !r.running && t.inst != nil && t.now().Sub(r.last) >= gap
	waits := due && t.picks.running
	if due && !waits {
		r.running, r.last, r.problem = true, t.now(), ""
		go t.scanRising(date, m)
	}
	state, problem := "ready", r.problem
	if t.inst == nil {
		problem = "The NSE share list has not been downloaded yet. Trying again."
	}
	if r.running || waits {
		state = "loading"
	} else if problem != "" {
		state = "stopped"
	}
	items := r.Items
	if items == nil {
		items = []Rise{}
	}
	return map[string]any{"waits": waits, "state": state, "done": r.done, "total": r.total, "problem": problem, "live": live, "off": r.off == date, "today": r.Date == date, "date": r.Date, "next": r.last.Add(gap).UnixMilli(), "items": items}
}

func (t *Tracker) scanRising(date string, minute int) {
	t.mu.Lock()
	seen, queue := map[string]bool{}, []Instrument{}
	for _, s := range append(strings.Fields(large), t.symbols...) {
		if i, ok := t.inst[s]; ok && !seen[s] {
			seen[s] = true
			queue = append(queue, i)
		}
	}
	t.rising.done, t.rising.total = 0, len(queue)
	t.mu.Unlock()
	items, misses, empty, problem, stop := []Rise{}, 0, 0, "", false
	for _, i := range queue {
		c, err := t.up.Today(context.Background(), i.Key)
		if err != nil {
			misses, problem = misses+1, err.Error()
			stop = misses >= 4
		} else {
			misses = 0
			if c, d := latestDay(c); d == date && len(c) > 0 {
				items = append(items, measureRise(i, c))
			} else if empty++; empty >= 8 && len(items) == 0 {
				stop = true
			}
		}
		t.mu.Lock()
		t.rising.done++
		t.mu.Unlock()
		if stop {
			break
		}
		time.Sleep(t.pause)
	}
	sort.Slice(items, func(a, b int) bool { return items[a].Symbol < items[b].Symbol })
	t.mu.Lock()
	defer t.mu.Unlock()
	r := &t.rising
	r.running = false
	switch {
	case misses >= 4:
		r.problem = problem
	case stop:
		r.off = date
	case len(items) > 0:
		r.Date, r.Final, r.Items, r.off = date, minute > sessionMinutes, items, ""
		_ = t.store.Write("rising.json", r)
	}
}
