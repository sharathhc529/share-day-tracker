// Runs inside the app: reads prices, builds each day and answers the screens'
// /api requests, so no server is needed.
{
const P = window.Phone, N = 375, MAX = 30;
const START = ['BOSCHLTD', 'RELIANCE', 'TCS', 'INFY', 'HDFCBANK', 'ICICIBANK', 'SBIN', 'ITC', 'LT', 'BHARTIARTL'];
const waiting = new Map(); let nextId = 1;
window.phoneAnswer = (id, code, body) => { waiting.get(id)?.({code, body}); waiting.delete(id); };
const call = (how, ...a) => new Promise(done => { const id = nextId++; waiting.set(id, done); P[how](id, ...a); });
const load = (name, other) => { try { return JSON.parse(P.read(name)) ?? other; } catch { return other; } };

// Wall clock in India, whatever the phone's own time zone is.
const inIndia = ms => { const d = new Date(ms + 19800000).toISOString(); return {date: d.slice(0, 10), min: +d.slice(11, 13) * 60 + +d.slice(14, 16) - 555, dow: new Date(ms + 19800000).getUTCDay()}; };
const now = () => inIndia(Date.now());
const shift = (date, n) => new Date(Date.parse(date + 'T00:00:00Z') + n * 864e5).toISOString().slice(0, 10);
const open = () => { const n = now(); return n.dow > 0 && n.dow < 6 && n.min >= 0 && n.min <= N + 2; };

let failed = {};
let symbols = load('shares', START), list = null, day = {date: '', updated: 0, shares: []}, problem = '', ready = false, busy = null, again = false, last = 0, lastQuote = 0;
const prev = {};

const explain = code => {
  if (code === 401 || code === 403) return P.hasToken() ? 'Upstox rejected the token. It may have expired or been revoked. Add a new one in Settings, under Upstox token.' : 'Upstox asked for a token. Create a free Analytics Token in your Upstox account and add it in Settings, under Upstox token.';
  if (code === 429) return 'Upstox says there were too many requests. Trying again shortly.';
  return code ? `Upstox answered with error ${code}.` : 'Upstox could not be reached. Check your internet connection.';
};
const ask = async path => { const r = await call('prices', path); if (r.code !== 200) throw Error(explain(r.code)); return JSON.parse(r.body).data; };
const candles = async path => ((await ask('/v3/historical-candle/' + path)).candles || []).flatMap(([t, o, h, l, c, v]) => { const w = inIndia(Date.parse(t)); return c > 0 && w.date ? [{...w, o, h, l, c, v}] : []; });
const latest = L => { const date = L.reduce((a, x) => x.date > a ? x.date : a, ''); return {date, c: L.filter(x => x.date === date && x.min >= 0 && x.min < N).sort((a, b) => a.min - b.min)}; };

const push = (s, o, h, l, p, b, q) => { s.op.push(o); s.h.push(h); s.l.push(l); s.p.push(p); s.b.push(b); s.s.push(q); s.wb.push(0); s.ws.push(0); };
const fill = (s, n) => { while (s.p.length < n) { const p = s.p.at(-1) ?? s.prev; push(s, p, p, p, p, 0, 0); } };
function make([symbol, name], before, c) {
  const s = {id: symbol.toLowerCase(), name, symbol, prev: before, op: [], h: [], l: [], p: [], b: [], s: [], wb: [], ws: []};
  for (let i = 0; i < c[0].min; i++) push(s, c[0].o, c[0].o, c[0].o, c[0].o, 0, 0);
  for (const x of c) {
    fill(s, x.min);
    // Estimate: where the minute closed in its range. The real split is not published.
    const b = Math.round(x.h > x.l ? x.v * (x.c - x.l) / (x.h - x.l) : x.v / 2);
    push(s, x.o, x.h, x.l, x.c, b, x.v - b);
  }
  return s;
}
async function one(inst) {
  const key = encodeURIComponent(inst[2]), today = now().date;
  let {date, c} = latest(await candles(`intraday/${key}/minutes/1`));
  if (!c.length) ({date, c} = latest(await candles(`${key}/minutes/1/${today}/${shift(today, -10)}`)));
  if (!c.length) throw Error('No recent trades for ' + inst[0] + '.');
  if (prev[inst[2]]?.date !== date) {
    const d = (await candles(`${key}/days/1/${shift(date, -1)}/${shift(date, -15)}`)).filter(x => x.date < date).sort((a, b) => a.date < b.date ? 1 : -1);
    prev[inst[2]] = {date, price: d[0]?.c ?? c[0].o};
  }
  return {date, share: make(inst, prev[inst[2]].price, c)};
}
const saveDay = () => { if (day.date) P.write('days/' + day.date, JSON.stringify(day)); };

const busyAdd = s => again || day.shares.some(x => x.symbol === s);
async function refresh() {
  problem = ''; failed = {};
  try {
    if (!list) {
      const saved = load('list', null), fresh = saved && Date.now() - saved.at < 7 * 864e5;
      if (fresh) list = new Map(saved.items.map(x => [x[0], x]));
      else {
        const r = await call('shareList');
        const items = r.code === 200 ? JSON.parse(r.body) : saved?.items;
        if (!items?.length) throw Error(r.code ? `The NSE share list could not be downloaded (error ${r.code}).` : 'The NSE share list could not be downloaded. Check your internet connection.');
        if (r.code === 200) P.write('list', JSON.stringify({at: Date.now(), items}));
        list = new Map(items.map(x => [x[0], x]));
      }
    }
    const asked = [...symbols], got = {}, queue = [...asked];
    await Promise.all([1, 2, 3, 4].map(async () => { for (let s; (s = queue.shift());) try { if (!list.has(s)) throw Error(s + ' is not in the NSE share list.'); got[s] = await one(list.get(s)); } catch (e) { failed[s] = problem = e.message; } }));
    const date = Object.values(got).reduce((a, x) => x.date > a ? x.date : a, '');
    if (date) {
      const old = (day.date === date ? day : load('days/' + date, {shares: []})).shares;
      day = {date, updated: Date.now(), shares: asked.filter(s => symbols.includes(s)).flatMap(s => {
        const o = old.find(x => x.symbol === s), n = got[s]?.date === date ? got[s].share : null;
        if (!n) return o ? [o] : [];
        if (o) {
          for (let k = n.p.length; k < o.p.length; k++) push(n, o.op[k], o.h[k], o.l[k], o.p[k], o.b[k], o.s[k]);
          o.wb.forEach((v, k) => { n.wb[k] = v; n.ws[k] = o.ws[k]; });
          n.bids = o.bids; n.asks = o.asks;
        }
        return [n];
      })};
      saveDay();
    }
  } catch (e) { problem = e.message; }
  if (!day.date) { // offline: open the newest saved day
    const d = JSON.parse(P.list('days')).sort().at(-1);
    if (d) day = load('days/' + d, day);
  }
  if (day.date) for (const s of symbols) if (!failed[s] && list && !busyAdd(s)) failed[s] = 'No trades on the latest trading day.';
  ready = true; last = Date.now();
}
// Picks: about 200 large companies, read once a day at a gentle pace.
let picks = null, scan = null, picksProblem = '', scanned = [0, 0];
const picksDay = () => { const n = now(); let d = n.min >= 405 ? n.date : shift(n.date, -1); while ([0, 6].includes(new Date(d + 'T00:00:00Z').getUTCDay())) d = shift(d, -1); return d; };
function measure(c) {
  let move = 0, top = c[0].c, fall = 0;
  c.forEach((x, i) => { if (i) move += Math.abs(x.c / c[i - 1].c - 1) * 100; top = Math.max(top, x.c); fall = Math.max(fall, (1 - x.c / top) * 100); });
  const month = c.slice(-20);
  return {d: c.at(-1).date, price: c.at(-1).c, val: month.reduce((a, x) => a + x.c * x.v, 0) / month.length / 1e7, move: move / (c.length - 1), fall, ch: (c.at(-1).c / c[0].c - 1) * 100, c: c.map(x => x.c)};
}
async function scanPicks(key) {
  const all = LARGE.filter(s => list.has(s)), queue = all.filter(s => picks[s]?.k !== key);
  scanned = [all.length - queue.length, all.length]; picksProblem = '';
  let misses = 0, stop = false;
  await Promise.all([1, 2, 3].map(async () => { for (let s; !stop && (s = queue.shift());) {
    try {
      const i = list.get(s), c = (await candles(`${encodeURIComponent(i[2])}/days/1/${key}/${shift(key, -92)}`)).sort((a, b) => a.date < b.date ? -1 : 1);
      if (c.length >= 40) picks[s] = {s, n: i[1], k: key, ...measure(c)}; else delete picks[s];
      misses = 0;
    } catch (e) { picksProblem = e.message; if (++misses >= 4) stop = true; }
    scanned[0]++;
    await new Promise(r => setTimeout(r, 250));
  } }));
  for (const s of Object.keys(picks)) if (!all.includes(s)) delete picks[s];
  P.write('picks', JSON.stringify({key: stop ? '' : key, items: picks}));
  if (!stop) { picksProblem = ''; doneKey = key; }
}
let doneKey = '', lastScan = 0;
function picksNow() {
  if (!picks) { const s = load('picks', {key: '', items: {}}); picks = s.items; doneKey = s.key; }
  const key = picksDay();
  if (!scan && !riseJob && doneKey !== key && list && Date.now() - lastScan > (picksProblem ? 55e3 : 0)) { lastScan = Date.now(); scan = scanPicks(key).finally(() => { scan = null; }); }
  const items = Object.values(picks);
  const waits = !scan && riseJob && doneKey !== key;
  return {waits: !!waits, state: scan || waits ? 'loading' : doneKey === key ? 'ready' : 'stopped', done: scanned[0], total: scanned[1], problem: list ? picksProblem : problem || 'The NSE share list has not been downloaded yet. Trying again.', date: items.reduce((a, x) => x.d > a ? x.d : a, ''), items};
}

// Rising now: the same companies plus followed shares, read every 5 minutes while its screen is open.
let rise = null, riseJob = null, riseAt = 0, riseDone = [0, 0], riseProblem = '', riseOff = '';
const RISE = 3e5;
async function scanRise() {
  const n = now(), all = [...new Set([...LARGE, ...symbols])].filter(s => list.has(s)), queue = [...all], items = [];
  riseDone = [0, all.length]; riseProblem = '';
  let misses = 0, empty = 0, stop = false;
  await Promise.all([1, 2, 3, 4].map(async () => { for (let s; !stop && (s = queue.shift());) {
    try {
      const i = list.get(s), {date, c} = latest(await candles(`intraday/${encodeURIComponent(i[2])}/minutes/1`));
      misses = 0;
      if (date === n.date && c.length) {
        const v = c.reduce((a, x) => a + x.v, 0), by = new Map(c.map(x => [x.min, x.c])), m = c.at(-1).min, p = [];
        for (let k = c[0].min, x = c[0].c; k <= m; k++) p.push(x = by.get(k) ?? x);
        items.push({s, n: i[1], m, o: c[0].o, vw: v ? c.reduce((a, x) => a + x.c * x.v, 0) / v : 0, c: p.slice(-61)});
      } else if (++empty >= 8 && !items.length) { stop = true; riseOff = n.date; }
    } catch (e) { riseProblem = e.message; if (++misses >= 4) stop = true; }
    riseDone[0]++;
    await new Promise(r => setTimeout(r, 200));
  } }));
  if (!stop) riseProblem = '';
  if (items.length && !stop) { rise = {date: n.date, final: n.min >= N + 1, at: Date.now(), items}; riseOff = ''; P.write('rising', JSON.stringify(rise)); }
}
function riseNow() {
  rise ??= load('rising', {date: '', items: []});
  const n = now(), day = n.dow > 0 && n.dow < 6 && n.min >= 6, live = day && n.min <= N, due = live || day && !(rise.date === n.date && rise.final);
  const gap = riseProblem ? 6e4 : riseOff === n.date ? 18e5 : RISE;
  const waits = !riseJob && !!scan && due && Date.now() - riseAt >= gap;
  if (!riseJob && !scan && list && due && Date.now() - riseAt >= gap) { riseAt = Date.now(); riseJob = scanRise().finally(() => { riseJob = null; }); }
  return {waits, state: riseJob || waits ? 'loading' : riseProblem || !list ? 'stopped' : 'ready', done: riseDone[0], total: riseDone[1], problem: list ? riseProblem : problem || 'The NSE share list has not been downloaded yet. Trying again.', live, off: riseOff === n.date, today: rise.date === n.date, date: rise.date, next: riseAt + gap, items: rise.items};
}

// Any past trading day, read once from Upstox and then kept on the phone.
async function dayOn(date) {
  if (date > now().date) throw Error('That day has not happened yet.');
  const d = load('days/' + date, {date, updated: Date.now(), shares: []}), queue = symbols.filter(s => list?.has(s) && !d.shares.some(x => x.symbol === s));
  let bad = '';
  const got = [];
  await Promise.all([1, 2, 3, 4].map(async () => { for (let s; (s = queue.shift());) try {
    const i = list.get(s), key = encodeURIComponent(i[2]), {date: on, c} = latest(await candles(`${key}/minutes/1/${date}/${date}`));
    if (!c.length || on !== date) continue;
    const p = (await candles(`${key}/days/1/${shift(date, -1)}/${shift(date, -15)}`)).sort((a, b) => a.date < b.date ? 1 : -1)[0];
    got.push(make(i, p?.c ?? c[0].o, c));
  } catch (e) { bad = e.message; } }));
  if (got.length) { d.shares.push(...got); if (date < now().date && !bad) P.write('days/' + date, JSON.stringify(d)); }
  if (!d.shares.length) throw Error(bad || 'The exchange was closed on that day, or there are no prices for it.');
  return d;
}
async function quotes() {
  const n = now(), S = day.shares;
  lastQuote = Date.now();
  if (day.date !== n.date || !S.length || !list || n.min < 0 || n.min >= N) return;
  try {
    const q = Object.values(await ask('/v2/market-quote/quotes?instrument_key=' + encodeURIComponent(S.flatMap(s => list.get(s.symbol)?.[2] ?? []).join(','))));
    for (const s of S) {
      const x = q.find(y => y.instrument_token === list.get(s.symbol)?.[2]);
      if (!(x?.last_price > 0)) continue;
      fill(s, n.min + 1);
      const m = n.min; s.p[m] = x.last_price; s.h[m] = Math.max(s.h[m], x.last_price); s.l[m] = Math.min(s.l[m], x.last_price);
      s.wb[m] = x.total_buy_quantity || 0; s.ws[m] = x.total_sell_quantity || 0; s.bids = x.depth?.buy; s.asks = x.depth?.sell;
    }
    day.updated = Date.now();
  } catch (e) { problem = e.message; }
}
function step(force) {
  if (busy) { again ||= !!force; return busy; }
  // Rising now uses many requests, so followed shares are read less often while it runs.
  const many = Date.now() - riseAt < 36e4 && symbols.length > 8 ? 2 : 1;
  const every = open() ? (symbols.length > 15 ? 60e3 : 30e3) * many : day.date ? 18e5 : 60e3;
  const job = force || Date.now() - last >= every ? refresh : P.hasToken() && open() && Date.now() - lastQuote >= 5e3 ? quotes : null;
  if (job) busy = job().finally(() => { busy = null; if (again) { again = false; step(true); } });
  return busy;
}
setInterval(step, 1000);
window.phoneBack = () => { window.phoneWidgets?.(); if (ready && open()) step(true); };

const answer = (code, v) => new Response(code === 204 ? null : typeof v === 'string' ? v : JSON.stringify(v), {status: code});
const SAFE = /^[A-Za-z0-9-]{1,64}$/;
function route(method, url, body) {
  const u = new URL(url, location.href), [, , what, a, b] = u.pathname.split('/').map(decodeURIComponent);
  if (what === 'day') {
    const want = u.searchParams.get('date'), n = now();
    const wrap = d => answer(200, {day: d, ready, problem, failed, token: P.hasToken(), days: JSON.parse(P.list('days')).sort().reverse(), symbols, closed: d.date < n.date || n.min > N});
    if (!want || want === day.date) return wrap(day);
    if (!/^\d{4}-\d\d-\d\d$/.test(want)) return answer(404, 'No prices for that day.');
    return dayOn(want).then(wrap, e => answer(404, e.message));
  }
  if (what === 'picks') return answer(200, picksNow());
  if (what === 'rising') return answer(200, riseNow());
  if (what === 'since') return (async () => { // daily prices from a date
    const i = list?.get(a), from = u.searchParams.get('from') || '';
    if (!i || !/^\d{4}-\d\d-\d\d$/.test(from)) return answer(404, 'Prices for this share are not available yet.');
    try { return answer(200, (await candles(`${encodeURIComponent(i[2])}/days/1/${now().date}/${from}`)).filter(x => x.date >= from).sort((x, y) => x.date < y.date ? -1 : 1).map(({date, h, l, c}) => ({date, h, l, c}))); }
    catch (e) { return answer(502, e.message); }
  })();
  if (what === 'search') {
    const q = (u.searchParams.get('q') || '').trim().toUpperCase();
    if (!list) return answer(503, 'The NSE share list has not been downloaded yet. ' + (problem || 'Try again in a minute.'));
    const L = q.length < 2 ? [] : [...list.values()].filter(x => x[0].includes(q) || x[1].toUpperCase().includes(q));
    return answer(200, L.sort((x, y) => y[0].startsWith(q) - x[0].startsWith(q) || (x[0] < y[0] ? -1 : 1)).slice(0, 8).map(x => ({symbol: x[0], name: x[1]})));
  }
  if (what === 'past') return (async () => { // recent days, to check how the rule did
    const i = list?.get(a);
    if (!i) return answer(404, 'Not available yet.');
    try {
      const today = now().date, c = await candles(`${encodeURIComponent(i[2])}/minutes/1/${today}/${shift(today, -21)}`), out = [];
      let before = 0;
      for (const date of [...new Set(c.map(x => x.date))].sort()) {
        const d = c.filter(x => x.date === date && x.min >= 0 && x.min < N).sort((x, y) => x.min - y.min);
        if (!d.length) continue;
        if (before) out.push({date, share: make(i, before, d)});
        before = d.at(-1).c;
      }
      return answer(200, out);
    } catch (e) { return answer(502, e.message); }
  })();
  if (what === 'shares') {
    if (method === 'PUT') {
      if (!list?.has(a)) return answer(404, 'That share is not in the NSE list.');
      if (symbols.includes(a)) return answer(409, 'You already follow that share.');
      if (symbols.length >= MAX) return answer(409, 'You can follow up to 30 shares. Remove one first.');
      symbols = [...symbols, a];
    } else {
      if (symbols.length === 1) return answer(409, 'Keep at least one share.');
      symbols = symbols.filter(x => x !== a); day.shares = day.shares.filter(x => x.symbol !== a);
    }
    if (!P.write('shares', JSON.stringify(symbols))) return answer(500, 'Could not save the share list.');
    step(true); return answer(204);
  }
  if (what === 'docs' && (a === 'logs' || a === 'own')) {
    if (method === 'GET') return answer(200, Object.fromEntries(JSON.parse(P.list(a)).flatMap(id => { const v = load(a + '/' + id, null); return v ? [[id, v]] : []; })));
    if (!SAFE.test(b || '')) return answer(404, 'Not found');
    return (method === 'PUT' ? P.write(a + '/' + b, body) : P.remove(a + '/' + b)) ? answer(204) : answer(500, 'Could not save on this phone.');
  }
  return answer(404, 'Not found');
}
window.fetch = async (url, o = {}) => route(o.method || 'GET', url, o.body);
window.phoneToken = t => { const ok = P.setToken(t); if (ok) step(true); return ok; };

window.phoneUpdate = {check: () => call('checkUpdate'), install: () => call('installUpdate')};

// Follow the phone's light or dark setting. Older WebViews lack light-dark().
const css = [...document.querySelectorAll('style')].map(e => [e, e.textContent]), modern = CSS.supports('color', 'light-dark(#fff,#000)');
window.phoneTheme = dark => {
  document.documentElement.dataset.theme = dark ? 'dark' : 'light';
  if (!modern) for (const [e, t] of css) e.textContent = t.replace(/light-dark\((#\w+),(#\w+)\)/g, dark ? '$2' : '$1');
};
phoneTheme(P.dark());
}
