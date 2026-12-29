package main

import (
	"context"
	"errors"
	"log"
	"math"
	"sort"
	"strings"
	"sync"
	"time"
)

var ist = time.FixedZone("IST", 5*3600+1800)

const (
	sessionMinutes = 375 // 9:15 to 3:30
	maxShares      = 30  // keeps well inside Upstox's 2,000 requests per 30 minutes
)

// Share is one share's day, one entry per minute from 9:15.
type Share struct {
	ID     string    `json:"id"`
	Name   string    `json:"name"`
	Symbol string    `json:"symbol"`
	Prev   float64   `json:"prev"`
	Open   []float64 `json:"op"`
	High   []float64 `json:"h"`
	Low    []float64 `json:"l"`
	Price  []float64 `json:"p"`
	Buy    []float64 `json:"b"`  // estimated bought quantity
	Sell   []float64 `json:"s"`  // estimated sold quantity
	WaitB  []float64 `json:"wb"` // real quantity waiting to buy, 0 if unknown
	WaitS  []float64 `json:"ws"`
	Bids   []Level   `json:"bids,omitempty"`
	Asks   []Level   `json:"asks,omitempty"`
}

type Day struct {
	Date    string   `json:"date"`
	Updated int64    `json:"updated"`
	Shares  []*Share `json:"shares"`
}

type prevClose struct {
	date  string
	price float64
}

type Tracker struct {
	up    *Upstox
	store *Store
	now   func() time.Time
	wake  chan struct{}
	pause time.Duration // between requests in the daily Picks check

	mu      sync.Mutex
	symbols []string
	inst    map[string]Instrument
	day     Day
	prev    map[string]prevClose
	problem string
	ready   bool
	picks   picks
	rising  rising
}

func NewTracker(u *Upstox, s *Store) *Tracker {
	t := &Tracker{up: u, store: s, now: time.Now, wake: make(chan struct{}, 1), pause: 120 * time.Millisecond, prev: map[string]prevClose{}}
	if s.Read("shares.json", &t.symbols) != nil {
		t.symbols = []string{"BOSCHLTD", "RELIANCE", "TCS", "INFY", "HDFCBANK", "ICICIBANK", "SBIN", "ITC", "LT", "BHARTIARTL"}
	}
	return t
}

func minuteOf(at time.Time) int { at = at.In(ist); return at.Hour()*60 + at.Minute() - 555 }

func (t *Tracker) open() bool {
	n := t.now().In(ist)
	m := minuteOf(n)
	return n.Weekday() != time.Saturday && n.Weekday() != time.Sunday && m >= 0 && m <= sessionMinutes+2
}

// latestDay keeps only the candles of the newest date, oldest first.
func latestDay(c []Candle) ([]Candle, string) {
	date := ""
	for _, x := range c {
		date = max(date, x.At.Format(time.DateOnly))
	}
	var out []Candle
	for _, x := range c {
		if m := minuteOf(x.At); x.At.Format(time.DateOnly) == date && m >= 0 && m < sessionMinutes {
			out = append(out, x)
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].At.Before(out[j].At) })
	return out, date
}

// split estimates bought and sold quantity from where the minute closed
// within its range. Exchanges do not publish the real split.
func split(c Candle) (float64, float64) {
	if c.High <= c.Low {
		return math.Round(c.Volume / 2), c.Volume - math.Round(c.Volume/2)
	}
	b := math.Round(c.Volume * (c.Close - c.Low) / (c.High - c.Low))
	return b, c.Volume - b
}

func (s *Share) push(o, h, l, p, b, q float64) {
	s.Open, s.High, s.Low, s.Price = append(s.Open, o), append(s.High, h), append(s.Low, l), append(s.Price, p)
	s.Buy, s.Sell = append(s.Buy, b), append(s.Sell, q)
	s.WaitB, s.WaitS = append(s.WaitB, 0), append(s.WaitS, 0)
}

// fill adds flat minutes with no trades until the day has n minutes.
func (s *Share) fill(n int) {
	for len(s.Price) < n {
		p := s.Prev
		if k := len(s.Price); k > 0 {
			p = s.Price[k-1]
		}
		s.push(p, p, p, p, 0, 0)
	}
}

func makeShare(i Instrument, prev float64, c []Candle) *Share {
	s := &Share{ID: strings.ToLower(i.Symbol), Name: i.Name, Symbol: i.Symbol, Prev: prev}
	for k, x := range c {
		m := minuteOf(x.At)
		if k == 0 && m > 0 { // no trade in the first minutes: start at the first price
			for j := 0; j < m; j++ {
				s.push(x.Open, x.Open, x.Open, x.Open, 0, 0)
			}
		}
		s.fill(m)
		b, q := split(x)
		s.push(x.Open, x.High, x.Low, x.Close, b, q)
	}
	return s
}

func (t *Tracker) load(ctx context.Context, i Instrument) (*Share, string, error) {
	now := t.now().In(ist)
	c, err := t.up.Today(ctx, i.Key)
	if err != nil {
		return nil, "", err
	}
	c, date := latestDay(c)
	if len(c) == 0 { // closed, a holiday or before 9:15: use the last trading day
		if c, err = t.up.Past(ctx, i.Key, "minutes", now.AddDate(0, 0, -10), now); err != nil {
			return nil, "", err
		}
		if c, date = latestDay(c); len(c) == 0 {
			return nil, "", errors.New("no recent trades for " + i.Symbol)
		}
	}
	t.mu.Lock()
	pc := t.prev[i.Key]
	t.mu.Unlock()
	if pc.date != date {
		d, _ := time.ParseInLocation(time.DateOnly, date, ist)
		days, err := t.up.Past(ctx, i.Key, "days", d.AddDate(0, 0, -15), d.AddDate(0, 0, -1))
		if err != nil {
			return nil, "", err
		}
		pc = prevClose{date: date, price: c[0].Open} // a share on its first day has no earlier close
		last := time.Time{}
		for _, x := range days {
			if x.At.After(last) && x.At.Format(time.DateOnly) < date {
				last, pc.price = x.At, x.Close
			}
		}
		t.mu.Lock()
		t.prev[i.Key] = pc
		t.mu.Unlock()
	}
	return makeShare(i, pc.price, c), date, nil
}

func (t *Tracker) instruments(ctx context.Context) error {
	t.mu.Lock()
	have := t.inst != nil
	t.mu.Unlock()
	if have {
		return nil
	}
	list, err := t.up.Instruments(ctx)
	if err != nil {
		if t.store.Read("instruments.json", &list) != nil {
			return err
		}
	} else if e := t.store.Write("instruments.json", list); e != nil {
		log.Print(e)
	}
	m := make(map[string]Instrument, len(list))
	for _, i := range list {
		m[i.Symbol] = i
	}
	t.mu.Lock()
	t.inst = m
	t.mu.Unlock()
	return nil
}

// Refresh reads every share again. A share that fails keeps its last good data.
func (t *Tracker) Refresh(ctx context.Context) {
	if err := t.instruments(ctx); err != nil {
		t.finish(err)
		return
	}
	t.mu.Lock()
	symbols := append([]string(nil), t.symbols...)
	inst := t.inst
	t.mu.Unlock()
	type result struct {
		s    *Share
		date string
		err  error
	}
	res := make([]result, len(symbols))
	gate, wg := make(chan struct{}, 4), sync.WaitGroup{}
	for n, sym := range symbols {
		i, ok := inst[sym]
		if !ok {
			res[n].err = errors.New(sym + " is not in the NSE share list")
			continue
		}
		wg.Add(1)
		go func() {
			defer wg.Done()
			gate <- struct{}{}
			defer func() { <-gate }()
			res[n].s, res[n].date, res[n].err = t.load(ctx, i)
		}()
	}
	wg.Wait()
	date := ""
	var bad error
	for _, r := range res {
		date = max(date, r.date)
		if r.err != nil {
			bad = r.err
		}
	}
	if date == "" {
		t.finish(bad)
		return
	}
	t.mu.Lock()
	old := map[string]*Share{}
	if t.day.Date == "" {
		var saved Day
		if t.store.Read("days/"+date+".json", &saved) == nil {
			t.day = saved
		}
	}
	if t.day.Date == date {
		for _, s := range t.day.Shares {
			old[s.Symbol] = s
		}
	}
	keep := map[string]bool{}
	for _, s := range t.symbols {
		keep[s] = true
	}
	next := Day{Date: date, Updated: t.now().UnixMilli()}
	for n, r := range res {
		o := old[symbols[n]]
		if !keep[symbols[n]] {
			continue
		}
		if r.s == nil || r.date != date {
			if o != nil {
				next.Shares = append(next.Shares, o)
			}
			continue
		}
		if o != nil { // carry over the order quantities seen earlier today
			copy(r.s.WaitB, o.WaitB)
			copy(r.s.WaitS, o.WaitS)
			for k := len(r.s.Price); k < len(o.Price); k++ { // candles arrive a little later than quotes
				r.s.push(o.Open[k], o.High[k], o.Low[k], o.Price[k], o.Buy[k], o.Sell[k])
				r.s.WaitB[k], r.s.WaitS[k] = o.WaitB[k], o.WaitS[k]
			}
			r.s.Bids, r.s.Asks = o.Bids, o.Asks
		}
		next.Shares = append(next.Shares, r.s)
	}
	t.day = next
	t.mu.Unlock()
	t.finish(bad)
}

func (t *Tracker) finish(err error) {
	t.mu.Lock()
	defer t.mu.Unlock()
	t.ready = true
	t.problem = ""
	if err != nil {
		t.problem = err.Error()
		log.Print(err)
	}
	if t.day.Date != "" {
		if e := t.store.Write("days/"+t.day.Date+".json", t.day); e != nil {
			log.Print(e)
		}
	}
}

// Quotes adds waiting orders and the newest price. Needs a token.
func (t *Tracker) Quotes(ctx context.Context) {
	now := t.now().In(ist)
	m := minuteOf(now)
	t.mu.Lock()
	var keys []string
	for _, s := range t.day.Shares {
		keys = append(keys, t.inst[s.Symbol].Key)
	}
	today := t.day.Date == now.Format(time.DateOnly)
	t.mu.Unlock()
	if !today || len(keys) == 0 || m < 0 || m >= sessionMinutes {
		return
	}
	q, err := t.up.Quotes(ctx, keys)
	t.mu.Lock()
	defer t.mu.Unlock()
	if err != nil {
		t.problem = err.Error()
		return
	}
	for _, s := range t.day.Shares {
		x, ok := q[t.inst[s.Symbol].Key]
		if !ok || x.Last <= 0 {
			continue
		}
		s.fill(m + 1)
		s.Price[m] = x.Last
		s.High[m], s.Low[m] = max(s.High[m], x.Last), min(s.Low[m], x.Last)
		s.WaitB[m], s.WaitS[m], s.Bids, s.Asks = x.Buy, x.Sell, x.Depth.Buy, x.Depth.Sell
	}
	t.day.Updated = now.UnixMilli()
}

func (t *Tracker) Run(ctx context.Context) {
	t.Refresh(ctx)
	last := time.Now()
	tick := time.NewTicker(5 * time.Second)
	defer tick.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.wake:
			t.Refresh(ctx)
			last = time.Now()
		case <-tick.C:
			every := 30 * time.Minute
			t.mu.Lock()
			if t.day.Date == "" {
				every = time.Minute
			}
			if t.open() {
				every = 30 * time.Second
				if len(t.symbols) > 15 {
					every = time.Minute
				}
				// Rising now uses many requests, so read followed shares less often.
				if len(t.symbols) > 8 && t.now().Sub(t.rising.last) < riseEvery+time.Minute {
					every *= 2
				}
			}
			t.mu.Unlock()
			if time.Since(last) >= every {
				t.Refresh(ctx)
				last = time.Now()
			} else if t.up.Token != "" && t.open() {
				t.Quotes(ctx)
			}
		}
	}
}

func (t *Tracker) Wake() {
	select {
	case t.wake <- struct{}{}:
	default:
	}
}

type PastDay struct {
	Date  string `json:"date"`
	Share *Share `json:"share"`
}

// Past returns recent trading days, so the screens can check how the rule did.
func (t *Tracker) Past(ctx context.Context, symbol string) ([]PastDay, error) {
	t.mu.Lock()
	i, ok := t.inst[symbol]
	t.mu.Unlock()
	if !ok {
		return nil, errors.New("that share is not available yet")
	}
	now := t.now().In(ist)
	c, err := t.up.Past(ctx, i.Key, "minutes", now.AddDate(0, 0, -21), now)
	if err != nil {
		return nil, err
	}
	days := map[string][]Candle{}
	var dates []string
	for _, x := range c {
		d := x.At.Format(time.DateOnly)
		if days[d] == nil {
			dates = append(dates, d)
		}
		days[d] = append(days[d], x)
	}
	sort.Strings(dates)
	out, prev := []PastDay{}, 0.0
	for _, d := range dates {
		day, _ := latestDay(days[d])
		if len(day) == 0 {
			continue
		}
		if prev > 0 {
			out = append(out, PastDay{d, makeShare(i, prev, day)})
		}
		prev = day[len(day)-1].Close
	}
	return out, nil
}

// DayOn returns any past trading day, read once from Upstox and then kept.
func (t *Tracker) DayOn(ctx context.Context, date string) (*Day, error) {
	d, err := time.ParseInLocation(time.DateOnly, date, ist)
	if err != nil || d.After(t.now()) {
		return nil, errors.New("Pick a date up to today.")
	}
	day := &Day{Date: date, Updated: t.now().UnixMilli()}
	_ = t.store.Read("days/"+date+".json", day)
	have := map[string]bool{}
	for _, s := range day.Shares {
		have[s.Symbol] = true
	}
	t.mu.Lock()
	var want []Instrument
	for _, s := range t.symbols {
		if i, ok := t.inst[s]; ok && !have[s] {
			want = append(want, i)
		}
	}
	t.mu.Unlock()
	res, bad := make([]*Share, len(want)), make([]error, len(want))
	gate, wg := make(chan struct{}, 4), sync.WaitGroup{}
	for n, i := range want {
		wg.Add(1)
		go func() {
			defer wg.Done()
			gate <- struct{}{}
			defer func() { <-gate }()
			c, err := t.up.Past(ctx, i.Key, "minutes", d, d)
			c, on := latestDay(c)
			if err != nil || len(c) == 0 || on != date {
				bad[n] = err
				return
			}
			days, err := t.up.Past(ctx, i.Key, "days", d.AddDate(0, 0, -15), d.AddDate(0, 0, -1))
			if err != nil {
				bad[n] = err
				return
			}
			prev, last := c[0].Open, time.Time{}
			for _, x := range days {
				if x.At.After(last) {
					last, prev = x.At, x.Close
				}
			}
			res[n] = makeShare(i, prev, c)
		}()
	}
	wg.Wait()
	var failed error
	added := false
	for n := range want {
		if bad[n] != nil {
			failed = bad[n]
		}
		if res[n] != nil {
			day.Shares, added = append(day.Shares, res[n]), true
		}
	}
	if len(day.Shares) == 0 {
		if failed != nil {
			return nil, failed
		}
		return nil, errors.New("The exchange was closed on that day, or there are no prices for it.")
	}
	if added && failed == nil && date < t.now().In(ist).Format(time.DateOnly) {
		if err := t.store.Write("days/"+date+".json", day); err != nil {
			log.Print(err)
		}
	}
	return day, nil
}

type DailyPrice struct {
	Date  string  `json:"date"`
	High  float64 `json:"h"`
	Low   float64 `json:"l"`
	Close float64 `json:"c"`
}

// Since returns daily prices from a date until now, oldest first.
func (t *Tracker) Since(ctx context.Context, symbol, from string) ([]DailyPrice, error) {
	f, err := time.ParseInLocation(time.DateOnly, from, ist)
	t.mu.Lock()
	i, ok := t.inst[symbol]
	t.mu.Unlock()
	if err != nil || !ok {
		return nil, errors.New("Prices for this share are not available yet.")
	}
	c, err := t.up.Past(ctx, i.Key, "days", f, t.now().In(ist))
	if err != nil {
		return nil, err
	}
	sort.Slice(c, func(a, b int) bool { return c[a].At.Before(c[b].At) })
	out := []DailyPrice{}
	for _, x := range c {
		out = append(out, DailyPrice{x.At.Format(time.DateOnly), x.High, x.Low, x.Close})
	}
	return out, nil
}
