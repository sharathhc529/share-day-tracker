package app.sharedaytracker;

import android.app.Activity;
import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Shows the screens and gives them files and prices through the Bridge. */
public class MainActivity extends Activity implements Guard.Host {
  static final String HOME = "https://app.local/index.html";
  private static final int SAVE = 1;
  private WebView web;
  private Market market;
  private Files files;
  private Updater updater;
  private Guard guard;
  private boolean loaded;
  private String toSave;
  private String screen; // the screen a widget asked for

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    screen = state == null ? asked(getIntent()) : null;
    Safe safe = new PhoneSafe();
    market = new Market(getNoBackupFilesDir(), safe);
    files = new Files(getFilesDir());
    updater = new Updater(getApplicationContext());
    web = new WebView(this);
    web.setBackgroundColor(0xFF101113);
    WebSettings s = web.getSettings();
    s.setJavaScriptEnabled(true);
    s.setDomStorageEnabled(true);
    s.setAllowFileAccess(false);
    s.setAllowContentAccess(false);
    web.setWebViewClient(new Pages());
    web.addJavascriptInterface(new Bridge(), "Phone");
    guard = new Guard(this, this, safe);
    FrameLayout both = new FrameLayout(this);
    both.addView(web);
    both.addView(guard.cover());
    setContentView(both);
  }

  private static String asked(Intent i) {
    String s = i == null ? null : i.getStringExtra("screen");
    return s != null && s.matches("(market|log|share-[a-z0-9&._-]{1,40})") ? s : null;
  }

  @Override
  protected void onNewIntent(Intent i) {
    super.onNewIntent(i);
    String s = asked(i);
    if (s == null) return;
    if (loaded) web.evaluateJavascript("location.hash=" + JSONObject.quote(Uri.encode(s)), null);
    else screen = s;
  }

  /** The screens load only after the guard lets the person in. */
  @Override
  public void opened() {
    web.setVisibility(View.VISIBLE);
    if (!loaded) web.loadUrl(screen == null ? HOME : HOME + "#" + Uri.encode(screen));
    screen = null;
    loaded = true;
  }

  @Override
  public void changed() {
    web.evaluateJavascript("window.phoneAccount&&phoneAccount()", null);
  }

  @Override
  public void run(Runnable r) {
    market.run(r);
  }

  @Override
  protected void onStart() {
    super.onStart();
    guard.start();
    if (guard.covered()) web.setVisibility(View.INVISIBLE);
  }

  @Override
  protected void onStop() {
    super.onStop();
    guard.stop();
    Widget.afterApp(getApplicationContext());
  }

  /** Serves the bundled files. Nothing else can load inside the app. */
  private class Pages extends WebViewClient {
    @Override
    public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
      String path = r.getUrl().getPath();
      if ("app.local".equals(r.getUrl().getHost()) && path != null && path.length() > 1) {
        try {
          String type = path.endsWith(".html") ? "text/html" : path.endsWith(".js") ? "text/javascript" : "font/woff2";
          return new WebResourceResponse(type, type.startsWith("text") ? "utf-8" : null, getAssets().open(path.substring(1)));
        } catch (IOException missing) {
          // fall through to an empty answer
        }
      }
      return new WebResourceResponse("text/plain", "utf-8", 404, "Not found", null, new ByteArrayInputStream(new byte[0]));
    }

    // Android 7 and later call this. No @Override, as the build library is Android 6.
    public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
      Uri u = r.getUrl();
      if ("app.local".equals(u.getHost())) return false;
      if ("https".equals(u.getScheme())) {
        try {
          startActivity(new Intent(Intent.ACTION_VIEW, u));
        } catch (RuntimeException noBrowser) {
          return true;
        }
      }
      return true;
    }
  }

  private void answer(final int id, final int code, final String body) {
    runOnUiThread(new Runnable() {
      @Override
      public void run() {
        if (!isDestroyed()) web.evaluateJavascript("phoneAnswer(" + id + "," + code + "," + JSONObject.quote(body) + ")", null);
      }
    });
  }

  private class Bridge {
    @JavascriptInterface
    public void prices(final int id, final String path) {
      market.run(new Runnable() {
        @Override
        public void run() {
          Market.Answer a = market.prices(path);
          answer(id, a.code, a.body);
        }
      });
    }

    @JavascriptInterface
    public void shareList(final int id) {
      market.run(new Runnable() {
        @Override
        public void run() {
          Market.Answer a = market.shareList();
          answer(id, a.code, a.body);
        }
      });
    }

    @JavascriptInterface
    public void checkUpdate(final int id) {
      market.run(new Runnable() {
        @Override
        public void run() {
          Market.Answer a = updater.check();
          answer(id, a.code, a.body);
        }
      });
    }

    @JavascriptInterface
    public void installUpdate(final int id) {
      market.run(new Runnable() {
        @Override
        public void run() {
          Market.Answer a = updater.install();
          answer(id, a.code, a.body);
        }
      });
    }

    @JavascriptInterface
    public String version() {
      return updater.version();
    }

    @JavascriptInterface
    public String account() {
      return guard.about();
    }

    @JavascriptInterface
    public void accountAction(final String what, final boolean on) {
      runOnUiThread(new Runnable() {
        @Override
        public void run() {
          if (guard.covered()) return;
          if ("signIn".equals(what)) guard.signIn.run();
          else if ("signOut".equals(what)) guard.signOut();
          else if ("lock".equals(what)) guard.setLock(on);
          else if ("private".equals(what)) guard.setPrivate(on);
          if (guard.covered()) web.setVisibility(View.INVISIBLE);
        }
      });
    }

    @JavascriptInterface
    public String widgets() {
      JSONArray out = new JSONArray();
      try {
        for (int id : Widget.ids(MainActivity.this)) out.put(new JSONObject().put("id", id).put("title", Widget.Setup.of(MainActivity.this, id).title()));
      } catch (JSONException never) {
        return "[]";
      }
      return out.toString();
    }

    @JavascriptInterface
    public void setUpWidget(final int id) {
      runOnUiThread(new Runnable() {
        @Override
        public void run() {
          startActivity(new Intent(MainActivity.this, WidgetSetup.class).setData(Uri.parse("widget:" + id)).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id));
        }
      });
    }

    @JavascriptInterface
    public void addWidget() {
      runOnUiThread(new Runnable() {
        @Override
        public void run() {
          if (!pinWidget()) tell("Press and hold your home screen, choose Widgets, then Share day tracker.");
        }
      });
    }

    @JavascriptInterface
    public boolean hasToken() {
      return market.hasToken();
    }

    @JavascriptInterface
    public boolean setToken(String t) {
      return market.setToken(t);
    }

    @JavascriptInterface
    public String read(String name) {
      return files.read(name);
    }

    @JavascriptInterface
    public boolean write(String name, String text) {
      return files.write(name, text);
    }

    @JavascriptInterface
    public boolean remove(String name) {
      return files.remove(name);
    }

    @JavascriptInterface
    public String list(String folder) {
      return new JSONArray(files.list(folder)).toString();
    }

    @JavascriptInterface
    public boolean dark() {
      return isDark(getResources().getConfiguration());
    }

    @JavascriptInterface
    public void save(final String name, final String text) {
      runOnUiThread(new Runnable() {
        @Override
        public void run() {
          toSave = text;
          Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("text/csv").putExtra(Intent.EXTRA_TITLE, name);
          try {
            startActivityForResult(i, SAVE);
          } catch (RuntimeException noPicker) {
            tell("This phone has no app to save files with.");
          }
        }
      });
    }
  }

  /** Asks the home screen to add a widget. Android 8 has this, but the build library does not. */
  private boolean pinWidget() {
    try {
      AppWidgetManager m = AppWidgetManager.getInstance(this);
      if (!(Boolean) AppWidgetManager.class.getMethod("isRequestPinAppWidgetSupported").invoke(m)) return false;
      PendingIntent then = PendingIntent.getActivity(this, 1, new Intent(this, WidgetSetup.class), PendingIntent.FLAG_UPDATE_CURRENT | Widget.MUTABLE);
      return (Boolean) AppWidgetManager.class.getMethod("requestPinAppWidget", ComponentName.class, Bundle.class, PendingIntent.class).invoke(m, new ComponentName(this, Widget.class), null, then);
    } catch (ReflectiveOperationException | RuntimeException e) {
      return false;
    }
  }

  private void tell(String message) {
    android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show();
  }

  @Override
  protected void onActivityResult(int request, int result, Intent data) {
    if (guard.result(request, result, data)) return;
    if (request != SAVE || result != RESULT_OK || data == null || toSave == null) return;
    try (OutputStream out = getContentResolver().openOutputStream(data.getData())) {
      out.write(toSave.getBytes("UTF-8"));
      tell("Saved");
    } catch (IOException | RuntimeException e) {
      tell("The file could not be saved.");
    }
    toSave = null;
  }

  static boolean isDark(Configuration c) {
    return (c.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
  }

  @Override
  public void onConfigurationChanged(Configuration c) {
    super.onConfigurationChanged(c);
    web.evaluateJavascript("window.phoneTheme&&phoneTheme(" + isDark(c) + ")", null);
  }

  @Override
  public void onBackPressed() {
    if (guard.covered()) moveTaskToBack(true);
    else if (web.canGoBack()) web.goBack();
    else super.onBackPressed();
  }

  @Override
  protected void onPause() {
    super.onPause();
    web.onPause();
    web.pauseTimers(); // no price requests while the app is hidden
  }

  @Override
  protected void onResume() {
    super.onResume();
    web.resumeTimers();
    web.onResume();
    web.evaluateJavascript("window.phoneBack&&phoneBack()", null);
  }

  @Override
  protected void onDestroy() {
    market.stop();
    web.destroy();
    super.onDestroy();
  }
}
