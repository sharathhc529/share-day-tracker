package app.sharedaytracker;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Prices and signals for the widgets, kept in one small file. */
class WidgetData {
  static final String FILE = "widgetdata";
  private static final String[] START = {"BOSCHLTD", "RELIANCE", "TCS", "INFY", "HDFCBANK", "ICICIBANK", "SBIN", "ITC", "LT", "BHARTIARTL"};
  private static final long DAY = 86400000L, INDIA = 19800000L;

  /** Fetches a price path; the real one is Market.prices. */
  interface Source {
    Market.Answer prices(String path);
  }

  /** A share bought in the log and not logged as sold since. */
  static class Held {
    String symbol, name;
    double price, quantity;
  }

  private static class Trouble extends Exception {
    Trouble(String m) {
      super(m);
    }
  }

  // India's calendar, whatever the phone's own time zone is.
  static String date(long ms) {
    java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT);
    f.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
    return f.format(new java.util.Date(ms + INDIA));
  }

  static int minute(long ms) {
    return (int) (Math.floorMod(ms + INDIA, DAY) / 60000) - 555;
  }

  private static boolean weekday(long ms) {
    int d = (int) Math.floorMod(Math.floorDiv(ms + INDIA, DAY) + 4, 7L); // 1 January 1970 was a Thursday; Sunday is 0
    return d > 0 && d < 6;
  }

  static boolean open(long now) {
    return weekday(now) && minute(now) >= 0 && minute(now) <= 377;
  }

  /** True while the exchange is open, and once more after it has closed. */
  static boolean due(long now, long fetched) {
    if (open(now)) return true;
    long end = now - Math.floorMod(now + INDIA, DAY) + (555 + 377) * 60000L;
    if (end > now) end -= DAY;
    while (!weekday(end)) end -= DAY;
    return fetched < end;
  }

  static List<String> followed(Files f) {
    List<String> out = new ArrayList<String>();
    try {
      JSONArray a = new JSONArray(f.read("shares"));
      for (int i = 0; i < a.length(); i++) out.add(a.getString(i));
    } catch (JSONException | RuntimeException none) {
      out.clear();
    }
    return out.isEmpty() ? new ArrayList<String>(Arrays.asList(START)) : out;
  }

  static List<Held> held(Files f) {
    Map<String, JSONObject> newest = new TreeMap<String, JSONObject>();
    for (String id : f.list("logs")) {
      try {
        JSONObject l = new JSONObject(f.read("logs/" + id));
        if (l.optBoolean("own") || "Watching".equals(l.optString("act")) || !(l.opt("d") instanceof String)) continue;
        String sid = l.getString("sid");
        JSONObject had = newest.get(sid);
        if (had == null || had.optLong("at") < l.optLong("at")) newest.put(sid, l);
      } catch (JSONException | RuntimeException skip) {
        continue;
      }
    }
    List<Held> out = new ArrayList<Held>();
    for (Map.Entry<String, JSONObject> e : newest.entrySet()) {
      JSONObject l = e.getValue();
      if (!"Bought".equals(l.optString("act")) || !(l.optDouble("p", 0) > 0)) continue;
      Held h = new Held();
      h.symbol = e.getKey().toUpperCase(java.util.Locale.ROOT);
      h.name = l.optString("name", h.symbol);
      h.price = l.optDouble("p");
      h.quantity = l.optDouble("q", 0);
      out.add(h);
    }
    return out;
  }

  static JSONObject load(Files f) {
    try {
      return new JSONObject(f.read(FILE));
    } catch (JSONException | RuntimeException none) {
      return new JSONObject();
    }
  }

  /** Reads the given shares again. A share that fails keeps its last good price. */
  static void refresh(final Files f, final Source source, Collection<String> symbols, final long now) {
    final JSONObject old = load(f), shares = new JSONObject();
    final String[] problem = {""};
    Map<String, String[]> list = new HashMap<String, String[]>();
    try {
      JSONArray items = new JSONObject(f.read("list")).getJSONArray("items");
      for (int i = 0; i < items.length(); i++) {
        JSONArray x = items.getJSONArray(i);
        list.put(x.getString(0), new String[] {x.getString(1), x.getString(2)});
      }
    } catch (JSONException | RuntimeException none) {
      problem[0] = "Open the app once to load the share list";
    }
    ExecutorService pool = Executors.newFixedThreadPool(4);
    for (final String s : symbols) {
      final JSONObject had = old.optJSONObject("s") == null ? null : old.optJSONObject("s").optJSONObject(s);
      final String[] about = list.get(s);
      pool.execute(new Runnable() {
        @Override
        public void run() {
          JSONObject got = had;
          try {
            if (about != null) got = one(source, about[0], about[1], had, now);
          } catch (Trouble e) {
            synchronized (problem) {
              problem[0] = e.getMessage();
            }
          } catch (JSONException | RuntimeException e) {
            synchronized (problem) {
              problem[0] = "Prices could not be read";
            }
          }
          synchronized (shares) {
            try {
              if (got != null) shares.put(s, got);
            } catch (JSONException never) {
              return;
            }
          }
        }
      });
    }
    pool.shutdown();
    try {
      pool.awaitTermination(3, TimeUnit.MINUTES);
      synchronized (shares) {
        f.write(FILE, new JSONObject().put("at", problem[0].isEmpty() ? now : old.optLong("at")).put("err", problem[0]).put("s", shares).toString());
      }
    } catch (InterruptedException stopped) {
      pool.shutdownNow();
      Thread.currentThread().interrupt();
    } catch (JSONException never) {
      return;
    }
  }

  private static JSONArray candles(Source source, String path) throws Trouble, JSONException {
    Market.Answer a = source.prices("/v3/historical-candle/" + path);
    if (a.code == 401 || a.code == 403) throw new Trouble("Upstox needs a token: open Settings in the app");
    if (a.code == 0) throw new Trouble("No internet connection");
    if (a.code != 200) throw new Trouble("Upstox error " + a.code);
    JSONObject data = new JSONObject(a.body).optJSONObject("data");
    JSONArray c = data == null ? null : data.optJSONArray("candles");
    return c == null ? new JSONArray() : c;
  }

  private static long time(String s) throws Trouble {
    try {
      return new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", java.util.Locale.ROOT).parse(s).getTime();
    } catch (java.text.ParseException e) {
      throw new Trouble("Prices could not be read");
    }
  }

  /** The newest day in the answer, oldest minute first; its date goes into date[0]. */
  private static double[][] day(JSONArray c, String[] date) throws Trouble, JSONException {
    date[0] = "";
    List<double[]> rows = new ArrayList<double[]>();
    for (int i = 0; i < c.length(); i++) {
      JSONArray x = c.getJSONArray(i);
      long t = time(x.getString(0));
      String d = date(t);
      int m = minute(t);
      if (m < 0 || m >= 375 || !(x.getDouble(4) > 0) || d.compareTo(date[0]) < 0) continue;
      if (d.compareTo(date[0]) > 0) {
        date[0] = d;
        rows.clear();
      }
      rows.add(new double[] {m, x.getDouble(1), x.getDouble(2), x.getDouble(3), x.getDouble(4), x.getDouble(5)});
    }
    double[][] out = rows.toArray(new double[0][]);
    Arrays.sort(out, new Comparator<double[]>() {
      @Override
      public int compare(double[] a, double[] b) {
        return Double.compare(a[0], b[0]);
      }
    });
    return out;
  }

  private static JSONObject one(Source source, String name, String key, JSONObject had, long now) throws Trouble, JSONException {
    String k;
    try {
      k = URLEncoder.encode(key, "UTF-8");
    } catch (UnsupportedEncodingException never) {
      throw new Trouble("Prices could not be read");
    }
    String[] date = {""};
    double[][] c = day(candles(source, "intraday/" + k + "/minutes/1"), date);
    if (c.length == 0) c = day(candles(source, k + "/minutes/1/" + date(now) + "/" + date(now - 10 * DAY)), date);
    if (c.length == 0) throw new Trouble("No recent trades");
    double before = c[0][1];
    if (had != null && date[0].equals(had.optString("d")) && had.optDouble("pc", 0) > 0) before = had.optDouble("pc");
    else {
      long t = time(date[0] + "T12:00:00+05:30");
      JSONArray days = candles(source, k + "/days/1/" + date(t - DAY) + "/" + date(t - 15 * DAY));
      long best = 0;
      for (int i = 0; i < days.length(); i++) {
        long at = time(days.getJSONArray(i).getString(0));
        if (at > best && date(at).compareTo(date[0]) < 0) {
          best = at;
          before = days.getJSONArray(i).getDouble(4);
        }
      }
    }
    Signals s = new Signals(c);
    int n = s.price.length, step = Math.max(1, n / 60);
    JSONArray line = new JSONArray();
    for (int i = 0; i < n; i += step) line.put(s.price[i]);
    line.put(s.price[n - 1]);
    return new JSONObject().put("n", name).put("p", s.price[n - 1]).put("pc", before).put("sig", s.signal).put("d", date[0]).put("m", n - 1).put("line", line);
  }
}
