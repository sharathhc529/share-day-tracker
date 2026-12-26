package app.sharedaytracker;

import android.util.JsonReader;
import android.util.JsonToken;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.GZIPInputStream;
import org.json.JSONArray;

/** Reads prices from Upstox. It can only read: there is no order code. */
class Market {
  static final String LIST = "https://assets.upstox.com/market-quote/instruments/exchange/NSE.json.gz";
  private final ExecutorService pool = Executors.newFixedThreadPool(4);
  private final File tokenFile;

  static class Answer {
    final int code;
    final String body;

    Answer(int code, String body) {
      this.code = code;
      this.body = body;
    }
  }

  /** The token is kept out of phone backups, and the screens never see it. */
  Market(File privateFolder) {
    tokenFile = new File(privateFolder, "token");
  }

  void run(Runnable r) {
    pool.execute(r);
  }

  void stop() {
    pool.shutdown();
  }

  synchronized boolean hasToken() {
    return tokenFile.length() > 0;
  }

  synchronized boolean setToken(String t) {
    t = t == null ? "" : t.trim();
    if (t.isEmpty()) return !tokenFile.exists() || tokenFile.delete();
    if (!t.matches("[A-Za-z0-9._~+/=-]{20,4000}")) return false;
    try (FileOutputStream out = new FileOutputStream(tokenFile)) {
      out.write(t.getBytes("UTF-8"));
      return true;
    } catch (IOException e) {
      return false;
    }
  }

  private synchronized String token() throws IOException {
    return hasToken() ? new String(java.nio.file.Files.readAllBytes(tokenFile.toPath()), "UTF-8") : null;
  }

  private static HttpURLConnection open(String url) throws IOException {
    HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
    c.setConnectTimeout(15000);
    c.setReadTimeout(30000);
    c.setInstanceFollowRedirects(false); // never carry the token to another site
    return c;
  }

  Answer prices(String path) {
    if (path == null || !path.matches("/(v3/historical-candle/|v2/market-quote/quotes\\?)[A-Za-z0-9%/?=_,.-]+") || path.contains("..")) return new Answer(400, "");
    HttpURLConnection c = null;
    try {
      c = open("https://api.upstox.com" + path);
      c.setRequestProperty("Accept", "application/json");
      String t = token();
      if (t != null) c.setRequestProperty("Authorization", "Bearer " + t);
      int code = c.getResponseCode();
      if (code != 200) return new Answer(code, "");
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      try (InputStream in = c.getInputStream()) {
        byte[] b = new byte[16384];
        for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
      }
      return new Answer(200, out.toString("UTF-8"));
    } catch (IOException | RuntimeException e) {
      return new Answer(0, "");
    } finally {
      if (c != null) c.disconnect();
    }
  }

  /** Android or the server may already have unpacked the file, so look first. */
  static InputStream unpack(InputStream in) throws IOException {
    BufferedInputStream b = new BufferedInputStream(in);
    b.mark(2);
    int one = b.read(), two = b.read();
    b.reset();
    return one == 0x1f && two == 0x8b ? new GZIPInputStream(b) : b;
  }

  /** Reads the large NSE file piece by piece and keeps only equity shares. */
  Answer shareList() {
    HttpURLConnection c = null;
    try {
      c = open(LIST);
      int code = c.getResponseCode();
      if (code != 200) return new Answer(code, "");
      JSONArray out = new JSONArray();
      try (JsonReader r = new JsonReader(new InputStreamReader(unpack(c.getInputStream()), "UTF-8"))) {
        r.beginArray();
        while (r.hasNext()) {
          String segment = "", type = "", key = "", symbol = "", name = "";
          r.beginObject();
          while (r.hasNext()) {
            String k = r.nextName();
            if (r.peek() != JsonToken.STRING) r.skipValue();
            else if (k.equals("segment")) segment = r.nextString();
            else if (k.equals("instrument_type")) type = r.nextString();
            else if (k.equals("instrument_key")) key = r.nextString();
            else if (k.equals("trading_symbol")) symbol = r.nextString();
            else if (k.equals("name")) name = r.nextString();
            else r.skipValue();
          }
          r.endObject();
          if (segment.equals("NSE_EQ") && type.equals("EQ")) out.put(new JSONArray().put(symbol).put(name).put(key));
        }
        r.endArray();
      }
      return new Answer(200, out.toString());
    } catch (IOException | RuntimeException e) {
      return new Answer(0, "");
    } finally {
      if (c != null) c.disconnect();
    }
  }
}
