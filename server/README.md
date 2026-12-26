# Share day tracker

A private, read-only app that follows NSE shares through the trading day: candles
with Bollinger Bands, SuperTrend and RSI, up / neutral / down signals, your own log
and a day report. It has no order code, so it cannot buy or sell.

## Run it

You need Go 1.25 or newer. There is nothing else to install.

    go run .

Then open http://localhost:8080. The first start downloads the NSE share list.
When the market is closed it shows the last trading day.

## If it asks for a token

The app first tries Upstox's price service without a token. If Upstox refuses, or
you also want the waiting buy and sell orders:

1. In your Upstox account, open Developer Apps, then the Analytics tab.
2. Choose Generate Token. It is free, read-only and lasts a year.
3. Copy `.env.example` to `.env`, paste it after `UPSTOX_TOKEN=` and restart.

Never commit `.env`. It is already in `.gitignore`.

## Open it on your phone

In `.env` set `LISTEN=0.0.0.0:8080` and an `APP_PASSWORD`, restart, then open
`http://<your computer's IP>:8080` on the same Wi-Fi. The user name is `me`.
This is plain HTTP, so use it only on a Wi-Fi network you trust.

## Host it online

The `Dockerfile` runs on any host that takes a container or a GitHub repo.

1. Put this folder in a **private** GitHub repo and connect it to the host.
2. In the host's settings add `APP_PASSWORD` (long and unique) and, if you use
   one, `UPSTOX_TOKEN`. The app will not start online without a password.
3. Attach a persistent disk at `/data`. Without one, your log is lost each time
   the host restarts the app.
4. Use the host's `https://` address. The user name is `me`.

On a phone, use the browser's Add to Home screen to open it like an app.

## What is real and what is estimated

| Shown | Source |
|---|---|
| Prices, highs, lows, volume | Upstox 1-minute candles, read every 30 seconds (every minute above 15 shares) |
| Buyers and sellers % | Estimated from where each minute closed in its range |
| Orders waiting | Upstox market quotes, every 5 seconds, only with a token |

Trades outside 9:15 to 3:30 are not included. The signals describe the day so far
and are not advice.

## Your data

Your log, share list and each day's prices are in the `data` folder. Back that
folder up to keep them. Upstox does not allow showing its market data to other
people, so keep the app for your own use.

## Files

- `main.go` web server and routes
- `tracker.go` reads prices and builds the day
- `upstox.go` Upstox requests; add another broker beside it
- `store.go` saves files
- `web/index.html` the screens
- `app_test.go` tests, run with `go test ./...`
