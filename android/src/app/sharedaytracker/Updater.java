package app.sharedaytracker;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Finds the latest GitHub release and hands its APK to Android to install. */
class Updater {
  static final String REPO = "sharathhc529/share-day-tracker";
  static final String PAGE = "https://github.com/" + REPO + "/releases/latest";
  static final String API = "https://api.github.com/repos/" + REPO + "/releases/latest";
  private static final String FILE = "https://github.com/" + REPO + "/releases/download/";
  private static final int MUTABLE = 0x02000000; // PendingIntent.FLAG_MUTABLE, Android 12
  private static final long BIGGEST = 50L << 20;
  private final Context app;
  private volatile String found;

  Updater(Context app) {
    this.app = app;
  }

  String version() {
    try {
      return app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionName;
    } catch (PackageManager.NameNotFoundException never) {
      return "0";
    }
  }

  static boolean newer(String a, String b) {
    String[] x = a.split("\\."), y = b.split("\\.");
    for (int i = 0; i < Math.max(x.length, y.length); i++) {
      int p = i < x.length ? Integer.parseInt(x[i]) : 0, q = i < y.length ? Integer.parseInt(y[i]) : 0;
      if (p != q) return p > q;
    }
    return false;
  }

  /** Picks the version, notes and APK address out of GitHub's answer. */
  static JSONObject read(String json, String current) throws JSONException {
    JSONObject r = new JSONObject(json), out = new JSONObject();
    String v = r.getString("tag_name").replaceFirst("^v", "");
    if (!v.matches("\\d{1,4}(\\.\\d{1,4}){0,3}")) throw new JSONException("version");
    JSONArray files = r.getJSONArray("assets");
    String url = "";
    for (int i = 0; i < files.length(); i++) {
      String u = files.getJSONObject(i).getString("browser_download_url");
      if (u.startsWith(FILE) && u.endsWith(".apk") && !u.contains("..")) url = u;
    }
    return out.put("version", v).put("newer", !url.isEmpty() && newer(v, current)).put("notes", r.optString("body", "")).put("url", url);
  }

  Market.Answer check() {
    HttpURLConnection c = null;
    try {
      c = (HttpURLConnection) new URL(API).openConnection();
      c.setConnectTimeout(15000);
      c.setReadTimeout(15000);
      c.setRequestProperty("Accept", "application/vnd.github+json");
      c.setRequestProperty("User-Agent", "share-day-tracker");
      int code = c.getResponseCode();
      if (code != 200) return new Market.Answer(code, "");
      ByteArrayOutputStream b = new ByteArrayOutputStream();
      try (InputStream in = c.getInputStream()) {
        copy(in, b, 2 << 20);
      }
      JSONObject r = read(b.toString("UTF-8"), version());
      found = r.getBoolean("newer") ? r.getString("url") : null;
      r.remove("url");
      return new Market.Answer(200, r.toString());
    } catch (IOException | JSONException | RuntimeException e) {
      return new Market.Answer(0, "");
    } finally {
      if (c != null) c.disconnect();
    }
  }

  private static void copy(InputStream in, OutputStream out, long limit) throws IOException {
    byte[] b = new byte[32768];
    for (int n; (n = in.read(b)) > 0; ) {
      if ((limit -= n) < 0) throw new IOException("too large");
      out.write(b, 0, n);
    }
  }

  /** Android checks the signature itself and refuses an APK signed by anyone else. */
  Market.Answer install() {
    String url = found;
    if (url == null) return new Market.Answer(404, "");
    PackageInstaller pi = app.getPackageManager().getPackageInstaller();
    int id = -1;
    HttpURLConnection c = null;
    try {
      c = (HttpURLConnection) new URL(url).openConnection();
      c.setConnectTimeout(15000);
      c.setReadTimeout(60000);
      if (c.getResponseCode() != 200) return new Market.Answer(c.getResponseCode(), "");
      PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
      p.setAppPackageName(app.getPackageName());
      id = pi.createSession(p);
      try (PackageInstaller.Session s = pi.openSession(id)) {
        try (InputStream in = c.getInputStream(); OutputStream out = s.openWrite("app", 0, -1)) {
          copy(in, out, BIGGEST);
          s.fsync(out);
        }
        Intent back = new Intent(app, InstallResult.class).setPackage(app.getPackageName());
        s.commit(PendingIntent.getBroadcast(app, id, back, PendingIntent.FLAG_UPDATE_CURRENT | MUTABLE).getIntentSender());
      }
      return new Market.Answer(200, "");
    } catch (IOException | RuntimeException e) {
      if (id >= 0) {
        try {
          pi.abandonSession(id);
        } catch (RuntimeException done) {
          return new Market.Answer(0, "");
        }
      }
      return new Market.Answer(0, "");
    } finally {
      if (c != null) c.disconnect();
    }
  }
}
