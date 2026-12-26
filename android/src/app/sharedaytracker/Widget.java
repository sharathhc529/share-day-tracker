package app.sharedaytracker;

import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.widget.RemoteViews;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** The home screen widget. Each one on the screen keeps its own settings. */
public class Widget extends AppWidgetProvider {
  static final String REFRESH = "app.sharedaytracker.REFRESH";
  static final int IMMUTABLE = 0x04000000, MUTABLE = 0x02000000; // PendingIntent flags from Android 6 and 12
  private static final int EVERY = 1, NOW = 2, MOST = 12;

  /** What one widget shows. */
  static class Setup {
    String type = "list"; // list, one or held
    List<String> shares = new ArrayList<String>(); // empty: every followed share
    int look; // 0 matches the phone, 1 dark, 2 light
    boolean hide; // hide rupee amounts

    static SharedPreferences store(Context c) {
      return c.getSharedPreferences("widgets", Context.MODE_PRIVATE);
    }

    static Setup of(Context c, int id) {
      Setup s = new Setup();
      try {
        JSONObject o = new JSONObject(store(c).getString("w" + id, "{}"));
        s.type = o.optString("type", "list");
        s.look = o.optInt("look");
        s.hide = o.optBoolean("hide");
        JSONArray a = o.optJSONArray("shares");
        for (int i = 0; a != null && i < a.length(); i++) s.shares.add(a.getString(i));
      } catch (JSONException e) {
        return new Setup();
      }
      return s;
    }

    void save(Context c, int id) {
      try {
        store(c).edit().putString("w" + id, new JSONObject().put("type", type).put("look", look).put("hide", hide).put("shares", new JSONArray(shares)).toString()).apply();
      } catch (JSONException never) {
        return;
      }
    }

    String title() {
      return type.equals("held") ? "Shares I hold" : type.equals("one") && !shares.isEmpty() ? shares.get(0) : "My shares";
    }
  }

  static int[] ids(Context c) {
    return AppWidgetManager.getInstance(c).getAppWidgetIds(new ComponentName(c, Widget.class));
  }

  /** Every share that some widget needs. */
  static Set<String> needed(Context c, Files f) {
    Set<String> out = new LinkedHashSet<String>();
    for (int id : ids(c)) {
      Setup s = Setup.of(c, id);
      if (s.type.equals("held")) for (WidgetData.Held h : WidgetData.held(f)) out.add(h.symbol);
      else {
        List<String> l = s.shares.isEmpty() ? WidgetData.followed(f) : s.shares;
        out.addAll(l.subList(0, Math.min(l.size(), s.type.equals("one") ? 1 : MOST)));
      }
    }
    return out;
  }

  static boolean signedOut(Context c) {
    return c.getSharedPreferences("guard", Context.MODE_PRIVATE).getBoolean("out", false);
  }

  static void schedule(Context c) {
    JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
    for (JobInfo j : js.getAllPendingJobs()) if (j.getId() == EVERY) return;
    js.schedule(new JobInfo.Builder(EVERY, new ComponentName(c, WidgetJob.class)).setPeriodic(15 * 60000L).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).build());
  }

  static void refreshNow(Context c) {
    if (ids(c).length == 0) return;
    JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
    js.schedule(new JobInfo.Builder(NOW, new ComponentName(c, WidgetJob.class)).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setOverrideDeadline(2000).build());
  }

  /** The log or list may have changed in the app: redraw, and fetch only what is missing or old. */
  static void afterApp(final Context c) {
    if (ids(c).length == 0) return;
    drawAll(c, false);
    Files f = new Files(c.getFilesDir());
    JSONObject data = WidgetData.load(f), all = data.optJSONObject("s");
    boolean missing = false;
    for (String s : needed(c, f)) missing |= all == null || !all.has(s);
    if (missing || WidgetData.due(System.currentTimeMillis(), data.optLong("at"))) refreshNow(c);
  }

  static boolean asked(int job) {
    return job == NOW;
  }

  @Override
  public void onReceive(Context c, Intent i) {
    if (REFRESH.equals(i.getAction())) {
      drawAll(c, true);
      refreshNow(c);
    } else super.onReceive(c, i);
  }

  @Override
  public void onUpdate(Context c, AppWidgetManager m, int[] ids) {
    schedule(c);
    drawAll(c, false);
    if (WidgetData.due(System.currentTimeMillis(), WidgetData.load(new Files(c.getFilesDir())).optLong("at"))) refreshNow(c);
  }

  @Override
  public void onAppWidgetOptionsChanged(Context c, AppWidgetManager m, int id, Bundle options) {
    draw(c, id, false);
  }

  @Override
  public void onDeleted(Context c, int[] ids) {
    SharedPreferences.Editor e = Setup.store(c).edit();
    for (int id : ids) e.remove("w" + id);
    e.apply();
  }

  @Override
  public void onDisabled(Context c) {
    ((JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE)).cancel(EVERY);
  }

  static void drawAll(Context c, boolean busy) {
    for (int id : ids(c)) draw(c, id, busy);
  }

  // Colours: ink, quiet text, up, down.
  private static final int[] DARK = {0xFFF5F5F5, 0xFFB4B8BD, 0xFF2BB5A0, 0xFFF0628F}, LIGHT = {0xFF101113, 0xFF53585F, 0xFF00796B, 0xFFB3134B};

  static String rupees(double n) {
    String s = String.format(Locale.ROOT, "%.2f", n), whole = s.substring(0, s.length() - 3), tail = s.substring(s.length() - 3);
    for (int i = whole.length() - 3; i > 0; i -= 2) whole = whole.substring(0, i) + "," + whole.substring(i); // 1,28,500
    return "₹" + whole + tail;
  }

  private static String percent(double n) {
    return (n > 0.004 ? "+" : n < -0.004 ? "−" : "") + String.format(Locale.ROOT, "%.2f%%", Math.abs(n));
  }

  private static String signal(int s) {
    return s > 0 ? "▲ Up" : s < 0 ? "▼ Down" : "● Neutral";
  }

  private static int colour(int[] k, double v) {
    return v > 0.004 ? k[2] : v < -0.004 ? k[3] : k[1];
  }

  static void draw(Context c, int id, boolean busy) {
    AppWidgetManager m = AppWidgetManager.getInstance(c);
    Setup s = Setup.of(c, id);
    Files f = new Files(c.getFilesDir());
    JSONObject data = WidgetData.load(f), all = data.optJSONObject("s");
    if (all == null) all = new JSONObject();
    Configuration conf = c.getResources().getConfiguration();
    boolean dark = s.look == 1 || s.look == 0 && (conf.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    int[] k = dark ? DARK : LIGHT;
    Bundle o = m.getAppWidgetOptions(id);
    boolean tall = conf.orientation != Configuration.ORIENTATION_LANDSCAPE;
    int high = o.getInt(tall ? AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT : AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT), wide = o.getInt(tall ? AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH : AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH);
    if (high <= 0) high = 110;
    if (wide <= 0) wide = 250;

    RemoteViews v = new RemoteViews(c.getPackageName(), R.layout.widget);
    v.setInt(R.id.root, "setBackgroundResource", dark ? R.drawable.widget_dark : R.drawable.widget_light);
    v.setTextColor(R.id.title, k[0]);
    v.setTextColor(R.id.when, k[1]);
    v.setTextColor(R.id.note, k[1]);
    v.setInt(R.id.refresh, "setColorFilter", k[1]);
    v.setInt(R.id.setup, "setColorFilter", k[1]);
    v.setOnClickPendingIntent(R.id.refresh, PendingIntent.getBroadcast(c, 0, new Intent(c, Widget.class).setAction(REFRESH), PendingIntent.FLAG_UPDATE_CURRENT | IMMUTABLE));
    v.setOnClickPendingIntent(R.id.setup, PendingIntent.getActivity(c, id, new Intent(c, WidgetSetup.class).setData(Uri.parse("widget:" + id)).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT | IMMUTABLE));
    v.setOnClickPendingIntent(R.id.title, app(c, s.type.equals("held") ? "log" : "market"));
    v.removeAllViews(R.id.rows);
    v.setTextViewText(R.id.title, s.title());
    v.setTextViewText(R.id.when, busy ? "Updating…" : "");
    String note = "";
    if (signedOut(c)) note = "Sign in to the app to see your shares.";
    else {
      int room = Math.max(1, (high - 46) / 44);
      String newest = "";
      int minute = 0, shown = 0, total = 0;
      if (s.type.equals("held")) {
        double sum = 0;
        List<WidgetData.Held> held = WidgetData.held(f);
        total = held.size();
        for (WidgetData.Held h : held) {
          JSONObject x = all.optJSONObject(h.symbol);
          double now = x == null ? 0 : x.optDouble("p"), gain = now > 0 ? (now - h.price) * h.quantity : 0, pct = now > 0 ? (now / h.price - 1) * 100 : 0;
          sum += gain;
          if (shown < room) {
            shown++;
            String under = h.quantity > 0 ? String.format(Locale.ROOT, "%.0f", h.quantity) + (s.hide ? " shares" : " at " + rupees(h.price)) : s.hide ? "" : "at " + rupees(h.price);
            row(c, v, k, h.symbol, h.name, under, k[1], now <= 0 ? "…" : s.hide || h.quantity <= 0 ? percent(pct) : (gain < 0 ? "−" : "+") + rupees(Math.abs(gain)), colour(k, pct), now <= 0 || s.hide || h.quantity <= 0 ? "" : percent(pct), colour(k, pct), wide);
          }
          if (x != null && x.optString("d").compareTo(newest) >= 0) {
            newest = x.optString("d");
            minute = Math.max(minute, x.optInt("m"));
          }
        }
        if (total == 0) note = "Nothing logged as bought yet.";
        else if (!s.hide && total > 1 && wide >= 220) v.setTextViewText(R.id.title, "Total " + (sum < 0 ? "−" : "+") + rupees(Math.abs(sum)));
      } else {
        List<String> l = s.shares.isEmpty() ? WidgetData.followed(f) : s.shares;
        boolean one = s.type.equals("one");
        l = l.subList(0, Math.min(l.size(), one ? 1 : MOST));
        total = l.size();
        for (String symbol : l) {
          JSONObject x = all.optJSONObject(symbol);
          if (x != null && x.optString("d").compareTo(newest) >= 0) {
            newest = x.optString("d");
            minute = Math.max(minute, x.optInt("m"));
          }
          if (shown >= room) continue;
          shown++;
          double p = x == null ? 0 : x.optDouble("p"), ch = p > 0 && x.optDouble("pc", 0) > 0 ? (p / x.optDouble("pc") - 1) * 100 : 0;
          int sig = x == null ? 0 : x.optInt("sig");
          if (one) single(c, v, k, symbol, x, p, ch, sig, wide, high);
          else row(c, v, k, symbol, x == null ? symbol : x.optString("n", symbol), x == null ? "Waiting for prices" : signal(sig), x == null ? k[1] : colour(k, sig), p > 0 ? rupees(p) : "…", k[0], p > 0 ? percent(ch) : "", colour(k, ch), wide);
        }
      }
      if (note.isEmpty()) note = data.optString("err");
      if (note.isEmpty() && shown < total) note = "+" + (total - shown) + " more. Make the widget taller to see them.";
      if (!busy && !newest.isEmpty()) v.setTextViewText(R.id.when, when(newest, minute));
    }
    v.setTextViewText(R.id.note, note);
    v.setViewVisibility(R.id.note, note.isEmpty() ? View.GONE : View.VISIBLE);
    m.updateAppWidget(id, v);
  }

  /** The time of the newest price, or its date when that is not today. */
  private static String when(String date, int minute) {
    if (!date.equals(WidgetData.date(System.currentTimeMillis()))) {
      String[] months = {"Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"};
      return Integer.parseInt(date.substring(8)) + " " + months[Integer.parseInt(date.substring(5, 7)) - 1];
    }
    int t = minute + 555, h = t / 60;
    return (h > 12 ? h - 12 : h) + ":" + String.format(Locale.ROOT, "%02d", t % 60) + (h < 12 ? " am" : " pm");
  }

  private static PendingIntent app(Context c, String screen) {
    return PendingIntent.getActivity(c, 0, new Intent(c, MainActivity.class).setData(Uri.parse("screen:" + Uri.encode(screen))).putExtra("screen", screen).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT | IMMUTABLE);
  }

  private static PendingIntent share(Context c, String symbol) {
    return app(c, "share-" + symbol.toLowerCase(Locale.ROOT));
  }

  private static void row(Context c, RemoteViews into, int[] k, String symbol, String name, String under, int underColour, String big, int bigColour, String small, int smallColour, int wide) {
    RemoteViews r = new RemoteViews(c.getPackageName(), R.layout.widget_row);
    r.setTextViewText(R.id.name, wide < 220 ? symbol : name);
    r.setTextColor(R.id.name, k[0]);
    r.setTextViewText(R.id.under, under);
    r.setTextColor(R.id.under, underColour);
    r.setTextViewText(R.id.big, big);
    r.setTextColor(R.id.big, bigColour);
    r.setTextViewText(R.id.small, small);
    r.setTextColor(R.id.small, smallColour);
    r.setOnClickPendingIntent(R.id.row, share(c, symbol));
    into.addView(R.id.rows, r);
  }

  private static void single(Context c, RemoteViews into, int[] k, String symbol, JSONObject x, double p, double ch, int sig, int wide, int high) {
    RemoteViews r = new RemoteViews(c.getPackageName(), R.layout.widget_one);
    r.setTextViewText(R.id.big, p > 0 ? rupees(p) : "Waiting for prices");
    r.setTextColor(R.id.big, k[0]);
    r.setTextViewText(R.id.small, p > 0 ? percent(ch) + " today" : "");
    r.setTextColor(R.id.small, colour(k, ch));
    r.setTextViewText(R.id.under, p > 0 ? signal(sig) : "");
    r.setTextColor(R.id.under, colour(k, sig));
    JSONArray line = x == null ? null : x.optJSONArray("line");
    boolean room = line != null && line.length() > 2 && high >= 130;
    r.setViewVisibility(R.id.line, room ? View.VISIBLE : View.GONE);
    if (room) r.setImageViewBitmap(R.id.line, line(line, x.optDouble("pc"), colour(k, ch), k[1]));
    r.setOnClickPendingIntent(R.id.row, share(c, symbol));
    into.addView(R.id.rows, r);
  }

  private static Bitmap line(JSONArray a, double before, int colour, int quiet) {
    int w = 600, h = 150;
    double lo = before, hi = before;
    for (int i = 0; i < a.length(); i++) {
      lo = Math.min(lo, a.optDouble(i));
      hi = Math.max(hi, a.optDouble(i));
    }
    double range = hi - lo == 0 ? 1 : hi - lo;
    Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
    Canvas canvas = new Canvas(b);
    Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    paint.setStyle(Paint.Style.STROKE);
    paint.setStrokeWidth(2);
    paint.setColor(quiet);
    float y = (float) (8 + (hi - before) / range * (h - 16));
    for (int x = 0; x < w; x += 16) canvas.drawLine(x, y, x + 8, y, paint);
    Path path = new Path();
    for (int i = 0; i < a.length(); i++) {
      float px = i * (w - 8f) / (a.length() - 1) + 4, py = (float) (8 + (hi - a.optDouble(i)) / range * (h - 16));
      if (i == 0) path.moveTo(px, py);
      else path.lineTo(px, py);
    }
    paint.setStrokeWidth(5);
    paint.setStrokeJoin(Paint.Join.ROUND);
    paint.setColor(colour);
    canvas.drawPath(path, paint);
    return b;
  }
}
