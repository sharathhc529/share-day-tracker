package main

import (
	"bufio"
	"compress/gzip"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"
)

// Upstox reads market data only. There is no order code in this app.
type Upstox struct {
	Base, InstrumentsURL, Token string
	HTTP                        *http.Client
}

type Instrument struct {
	Segment string `json:"segment"`
	Type    string `json:"instrument_type"`
	Key     string `json:"instrument_key"`
	Symbol  string `json:"trading_symbol"`
	Name    string `json:"name"`
}

type Candle struct {
	At                     time.Time
	Open, High, Low, Close float64
	Volume                 float64
}

type Level struct {
	Qty    float64 `json:"quantity"`
	Price  float64 `json:"price"`
	Orders int     `json:"orders"`
}

type Quote struct {
	Key   string  `json:"instrument_token"`
	Last  float64 `json:"last_price"`
	Buy   float64 `json:"total_buy_quantity"`
	Sell  float64 `json:"total_sell_quantity"`
	Depth struct {
		Buy  []Level `json:"buy"`
		Sell []Level `json:"sell"`
	} `json:"depth"`
}

var errNeedsToken = errors.New("Upstox asked for a token. Create a free Analytics Token and put it in the .env file as UPSTOX_TOKEN.")
var errBadToken = errors.New("Upstox rejected the token. It may have expired or been revoked. Create a new Analytics Token and update the .env file.")

func (u *Upstox) get(ctx context.Context, path string, out any) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u.Base+path, nil)
	if err != nil {
		return err
	}
	req.Header.Set("Accept", "application/json")
	if u.Token != "" {
		req.Header.Set("Authorization", "Bearer "+u.Token)
	}
	res, err := u.HTTP.Do(req)
	if err != nil {
		return fmt.Errorf("could not reach Upstox: %w", err)
	}
	defer res.Body.Close()
	switch {
	case res.StatusCode == 401 || res.StatusCode == 403:
		if u.Token == "" {
			return errNeedsToken
		}
		return errBadToken
	case res.StatusCode == 429:
		return errors.New("Upstox says there were too many requests. Trying again shortly.")
	case res.StatusCode != 200:
		b, _ := io.ReadAll(io.LimitReader(res.Body, 300))
		return fmt.Errorf("Upstox answered %d: %s", res.StatusCode, b)
	}
	return json.NewDecoder(io.LimitReader(res.Body, 32<<20)).Decode(out)
}

func (u *Upstox) candles(ctx context.Context, path string) ([]Candle, error) {
	var r struct {
		Data struct {
			Candles [][]any `json:"candles"`
		} `json:"data"`
	}
	if err := u.get(ctx, path, &r); err != nil {
		return nil, err
	}
	out := make([]Candle, 0, len(r.Data.Candles))
	for _, c := range r.Data.Candles {
		if len(c) < 6 {
			continue
		}
		s, _ := c[0].(string)
		at, err := time.Parse(time.RFC3339, s)
		if err != nil {
			return nil, fmt.Errorf("unexpected candle time %v", c[0])
		}
		var n [5]float64
		ok := true
		for i := range n {
			var good bool
			n[i], good = c[i+1].(float64)
			ok = ok && good
		}
		if ok && n[3] > 0 {
			out = append(out, Candle{at.In(ist), n[0], n[1], n[2], n[3], n[4]})
		}
	}
	return out, nil
}

func (u *Upstox) Today(ctx context.Context, key string) ([]Candle, error) {
	return u.candles(ctx, "/v3/historical-candle/intraday/"+url.PathEscape(key)+"/minutes/1")
}

// Past reads candles between two dates. unit is "minutes" or "days".
func (u *Upstox) Past(ctx context.Context, key, unit string, from, to time.Time) ([]Candle, error) {
	return u.candles(ctx, fmt.Sprintf("/v3/historical-candle/%s/%s/1/%s/%s", url.PathEscape(key), unit, to.Format(time.DateOnly), from.Format(time.DateOnly)))
}

func (u *Upstox) Quotes(ctx context.Context, keys []string) (map[string]Quote, error) {
	var r struct {
		Data map[string]Quote `json:"data"`
	}
	if err := u.get(ctx, "/v2/market-quote/quotes?instrument_key="+url.QueryEscape(strings.Join(keys, ",")), &r); err != nil {
		return nil, err
	}
	out := map[string]Quote{}
	for _, q := range r.Data {
		out[q.Key] = q
	}
	return out, nil
}

// Instruments downloads the list of NSE equity shares.
func (u *Upstox) Instruments(ctx context.Context) ([]Instrument, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u.InstrumentsURL, nil)
	if err != nil {
		return nil, err
	}
	res, err := u.HTTP.Do(req)
	if err != nil {
		return nil, fmt.Errorf("could not download the NSE share list: %w", err)
	}
	defer res.Body.Close()
	if res.StatusCode != 200 {
		return nil, fmt.Errorf("the NSE share list answered %d", res.StatusCode)
	}
	// Some servers unpack the file on the way, so look before unpacking.
	body := bufio.NewReader(res.Body)
	var z io.Reader = body
	if b, _ := body.Peek(2); len(b) == 2 && b[0] == 0x1f && b[1] == 0x8b {
		if z, err = gzip.NewReader(body); err != nil {
			return nil, err
		}
	}
	var all, eq []Instrument
	if err := json.NewDecoder(z).Decode(&all); err != nil {
		return nil, err
	}
	for _, i := range all {
		if i.Segment == "NSE_EQ" && i.Type == "EQ" {
			eq = append(eq, i)
		}
	}
	if len(eq) == 0 {
		return nil, errors.New("the NSE share list came back empty")
	}
	return eq, nil
}
