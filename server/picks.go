package main

import (
	"context"
	_ "embed"
	"math"
	"sort"
	"strings"
	"time"
)

// Large NSE companies searched by the Picks tab.
//
//go:embed large.txt
var large string

type Pick struct {
	Symbol string    `json:"s"`
	Name   string    `json:"n"`
	Key    string    `json:"k"` // the day it was checked for
	Date   string    `json:"d"`
	Price  float64   `json:"price"`
	Value  float64   `json:"val"`  // crore rupees traded on an average day
	Move   float64   `json:"move"` // average daily move, percent
	Fall   float64   `json:"fall"` // biggest fall from a high, percent
	Change float64   `json:"ch"`
	Closes []float64 `json:"c"`
}

type picks struct {
	Key         string          `json:"key"`
	Items       map[string]Pick `json:"items"`
	loaded      bool
	running     bool
	done, total int
	problem     string
	last        time.Time
}

// picksDay is the newest day whose closing prices should be available.
func (t *Tracker) picksDay() time.Time {
	d := t.now().In(ist)
	if minuteOf(d) < 405 {
		d = d.AddDate(0, 0, -1)
	}
	for d.Weekday() == time.Saturday || d.Weekday() == time.Sunday {
		d = d.AddDate(0, 0, -1)
	}
	return d
}

func measure(c []Candle) Pick {
	p := Pick{Date: c[len(c)-1].At.Format(time.DateOnly), Price: c[len(c)-1].Close, Change: (c[len(c)-1].Close/c[0].Close - 1) * 100}
	top := 0.0
	for i, x := range c {
		if i > 0 {
			p.Move += math.Abs(x.Close/c[i-1].Close-1) * 100
		}
		top = max(top, x.Close)
		p.Fall = max(p.Fall, (1-x.Close/top)*100)
		p.Closes = append(p.Closes, x.Close)
	}
	p.Move /= float64(len(c) - 1)
	month := c[max(0, len(c)-20):]
	for _, x := range month {
		p.Value += x.Close * x.Volume / 1e7 / float64(len(month))
	}
	return p
}

// Picks returns what is known and starts the daily check when it is due.
func (t *Tracker) Picks() map[string]any {
	day := t.picksDay()
	key := day.Format(time.DateOnly)
	t.mu.Lock()
	defer t.mu.Unlock()
	p := &t.picks
	if !p.loaded {
		p.loaded = true
		_ = t.store.Read("picks.json", p)
		if p.Items == nil {
			p.Items = map[string]Pick{}
		}
	}
	if !p.running && !t.rising.running && p.Key != key && t.inst != nil && (p.problem == "" || time.Since(p.last) > 55*time.Second) {
		p.running, p.last, p.problem = true, time.Now(), ""
		go t.scanPicks(day, key)
	}
	state, items, date, problem := "stopped", []Pick{}, "", p.problem
	waits := !p.running && t.rising.running && p.Key != key
	if p.running || waits {
		state = "loading"
	} else if p.Key == key {
		state = "ready"
	}
	for _, x := range p.Items {
		items = append(items, x)
		date = max(date, x.Date)
	}
	if t.inst == nil {
		problem = "The NSE share list has not been downloaded yet. Trying again."
	}
	return map[string]any{"waits": waits, "state": state, "done": p.done, "total": p.total, "problem": problem, "date": date, "items": items}
}

func (t *Tracker) scanPicks(day time.Time, key string) {
	t.mu.Lock()
	keep, queue := map[string]bool{}, []Instrument{}
	for _, s := range strings.Fields(large) {
		if i, ok := t.inst[s]; ok {
			keep[s] = true
			if t.picks.Items[s].Key != key {
				queue = append(queue, i)
			}
		}
	}
	t.picks.total, t.picks.done = len(keep), len(keep)-len(queue)
	t.mu.Unlock()
	misses, problem := 0, ""
	for _, i := range queue {
		c, err := t.up.Past(context.Background(), i.Key, "days", day.AddDate(0, 0, -92), day)
		sort.Slice(c, func(a, b int) bool { return c[a].At.Before(c[b].At) })
		t.mu.Lock()
		t.picks.done++
		if err != nil {
			misses, problem = misses+1, err.Error()
		} else if misses = 0; len(c) >= 40 {
			p := measure(c)
			p.Symbol, p.Name, p.Key = i.Symbol, i.Name, key
			t.picks.Items[i.Symbol] = p
		} else {
			delete(t.picks.Items, i.Symbol)
		}
		t.mu.Unlock()
		if misses >= 4 {
			break
		}
		time.Sleep(t.pause)
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	for s := range t.picks.Items {
		if !keep[s] {
			delete(t.picks.Items, s)
		}
	}
	t.picks.running = false
	if misses >= 4 {
		t.picks.problem = problem
	} else {
		t.picks.Key = key
	}
	_ = t.store.Write("picks.json", t.picks)
}
