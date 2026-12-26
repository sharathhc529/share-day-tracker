package app.sharedaytracker;

import android.accounts.Account;
import android.accounts.AccountManager;
import android.accounts.AccountManagerCallback;
import android.accounts.AccountManagerFuture;
import android.accounts.AuthenticatorException;
import android.accounts.OperationCanceledException;
import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Decides whether the screens may be seen: Google sign-in first, then the phone's own fingerprint
 * or PIN each time the app is opened. The first Google account to sign in becomes the owner.
 */
class Guard {
  static final int PICK = 11, UNLOCK = 12, APPROVE = 13;
  private static final String GOOGLE = "com.google";
  private static final String SCOPE = "oauth2:openid https://www.googleapis.com/auth/userinfo.email";
  private static final long AWAY = 60000; // lock again after a minute away

  interface Host {
    void opened();

    void changed();

    void run(Runnable r);
  }

  private final Activity app;
  private final Host host;
  private final Secret account; // {"owner": email, "in": true}, or {"guest": true}
  private final SharedPreferences settings;
  private final LinearLayout cover;
  private boolean open, asking, signing;
  private Account picked;
  private long left = -1;

  Guard(Activity app, Host host, Safe safe) {
    this.app = app;
    this.host = host;
    account = new Secret(new File(app.getNoBackupFilesDir(), "account"), safe);
    settings = app.getSharedPreferences("guard", Context.MODE_PRIVATE);
    cover = new LinearLayout(app);
    cover.setOrientation(LinearLayout.VERTICAL);
    cover.setGravity(Gravity.CENTER);
    cover.setBackgroundColor(0xFF101113);
    cover.setClickable(true);
    int p = dp(28);
    cover.setPadding(p, p, p, p);
    applyPrivate();
  }

  View cover() {
    return cover;
  }

  boolean covered() {
    return cover.getVisibility() == View.VISIBLE;
  }

  private JSONObject state() {
    String s = account.read();
    try {
      return s == null ? new JSONObject() : new JSONObject(s);
    } catch (JSONException e) {
      return new JSONObject();
    }
  }

  private String owner() {
    return state().optString("owner", "");
  }

  /** Remembered apart from the encrypted record, so losing that record does not open the app. */
  private boolean owned() {
    return settings.getBoolean("owned", false);
  }

  private boolean signedIn() {
    return !owner().isEmpty() && state().optBoolean("in");
  }

  private KeyguardManager keys() {
    return (KeyguardManager) app.getSystemService(Context.KEYGUARD_SERVICE);
  }

  /** On by default once signed in. It needs a screen lock on the phone. */
  private boolean lockOn() {
    return settings.getBoolean("lock", signedIn()) && keys().isDeviceSecure();
  }

  void start() {
    if (asking || signing) return;
    if (open && lockOn() && left >= 0 && SystemClock.elapsedRealtime() - left > AWAY) open = false;
    if (!open) check(true);
  }

  void stop() {
    left = SystemClock.elapsedRealtime();
  }

  private void check(boolean ask) {
    JSONObject s = state();
    if (owned() ? !s.optBoolean("in") : !owner().isEmpty()) signInAgain(null);
    else if (!owned() && !s.optBoolean("guest")) welcome(null);
    else if (lockOn()) {
      show("Share day tracker is locked", "Use your fingerprint, face or phone PIN to open it.", "Unlock", new Runnable() {
        @Override
        public void run() {
          unlock();
        }
      }, null, null);
      if (ask) unlock();
    } else enter();
  }

  private void welcome(String problem) {
    show("Share day tracker", problem != null ? problem : "Sign in with your Google account to keep your log and Upstox token to yourself. The app sees only your email address, and it stays on this phone.", "Sign in with Google", signIn, "Use without signing in", new Runnable() {
      @Override
      public void run() {
        try {
          account.write(new JSONObject().put("guest", true).toString());
        } catch (JSONException never) {
          return;
        }
        enter();
      }
    });
  }

  private void signInAgain(String problem) {
    show("Signed out", problem != null ? problem : owner().isEmpty() ? "Sign in again to open the app." : "This app belongs to " + hidden(owner()) + ". Sign in with that account to open it.", "Sign in with Google", signIn, null, null);
  }

  /** Shows a message on the cover, or in the app when it is already open. */
  private void refuse(String problem) {
    if (open) say(problem);
    else if (!owned()) welcome(problem);
    else signInAgain(problem);
  }

  /** Shown while waiting for Google, with a way out. */
  private void busy() {
    if (open) say("Signing in…");
    else show("Signing in…", "Waiting for Google.", "Start again", new Runnable() {
      @Override
      public void run() {
        signing = false;
        check(false);
      }
    }, null, null);
  }

  private void say(String m) {
    android.widget.Toast.makeText(app, m, android.widget.Toast.LENGTH_LONG).show();
  }

  private void enter() {
    open = true;
    left = -1;
    cover.setVisibility(View.GONE);
    host.opened();
  }

  private void unlock() {
    if (asking) return;
    Intent i = keys().createConfirmDeviceCredentialIntent("Share day tracker", "Confirm it is you");
    if (i == null) {
      enter();
      return;
    }
    asking = true;
    try {
      app.startActivityForResult(i, UNLOCK);
    } catch (RuntimeException e) {
      asking = false;
      say("This phone could not show its lock screen.");
    }
  }

  final Runnable signIn = new Runnable() {
    @Override
    public void run() {
      if (asking || signing) return;
      asking = true;
      try {
        app.startActivityForResult(AccountManager.newChooseAccountIntent(null, null, new String[] {GOOGLE}, null, null, null, null), PICK);
      } catch (RuntimeException e) {
        asking = false;
        refuse("This phone has no Google account to sign in with.");
      }
    }
  };

  boolean result(int request, int code, Intent data) {
    if (request != PICK && request != UNLOCK && request != APPROVE) return false;
    asking = false;
    if (request == APPROVE) { // Google's own approval page has closed: now the token can be asked for
      if (code == Activity.RESULT_OK && picked != null) token(picked, false);
      else refuse("Google sign-in was not approved.");
      return true;
    }
    if (request == UNLOCK) {
      if (code == Activity.RESULT_OK) enter();
      else check(false);
      return true;
    }
    String name = code == Activity.RESULT_OK && data != null ? data.getStringExtra(AccountManager.KEY_ACCOUNT_NAME) : null;
    if (name != null) token(picked = new Account(name, GOOGLE), true);
    return true;
  }

  private void token(final Account a, final boolean mayAsk) {
    signing = true;
    busy();
    final AccountManager am = AccountManager.get(app);
    am.getAuthToken(a, SCOPE, null, false, new AccountManagerCallback<Bundle>() {
      @Override
      public void run(AccountManagerFuture<Bundle> f) {
        try {
          Bundle r = f.getResult();
          Intent approve = (Intent) r.getParcelable(AccountManager.KEY_INTENT);
          if (approve != null) {
            signing = false;
            if (!mayAsk) {
              refuse("Google still wants approval. Try signing in once more.");
              return;
            }
            asking = true;
            approve.setFlags(approve.getFlags() & ~Intent.FLAG_ACTIVITY_NEW_TASK); // so its answer comes back here
            app.startActivityForResult(approve, APPROVE);
            return;
          }
          final String t = r.getString(AccountManager.KEY_AUTHTOKEN);
          if (t == null) throw new AuthenticatorException(String.valueOf(r.getString(AccountManager.KEY_ERROR_MESSAGE)));
          host.run(new Runnable() {
            @Override
            public void run() {
              final String[] why = {""};
              final String email = emailOf(t, why);
              am.invalidateAuthToken(GOOGLE, t); // used once, never stored
              app.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                  finish(email, why[0]);
                }
              });
            }
          });
        } catch (OperationCanceledException e) {
          signing = false;
          refuse("Sign-in was cancelled.");
        } catch (IOException e) {
          signing = false;
          refuse("Google could not be reached. Check your internet connection and try again.");
        } catch (AuthenticatorException | RuntimeException e) {
          signing = false;
          asking = false;
          String why = String.valueOf(e.getMessage());
          refuse(why.toUpperCase(java.util.Locale.ROOT).contains("UNREGISTERED") ? "Google does not know this app yet. Finish its one-time setup in Google Cloud, or wait a few hours if you just did." : "Google refused the sign-in. Reason: " + why);
        }
      }
    }, null);
  }

  /** Asks Google who the token belongs to. Returns null if it cannot confirm that. */
  private static String emailOf(String token, String[] why) {
    HttpURLConnection c = null;
    try {
      c = (HttpURLConnection) new URL("https://openidconnect.googleapis.com/v1/userinfo").openConnection();
      c.setConnectTimeout(15000);
      c.setReadTimeout(15000);
      c.setInstanceFollowRedirects(false);
      c.setRequestProperty("Authorization", "Bearer " + token);
      int code = c.getResponseCode();
      why[0] = "code " + code;
      if (code != 200) return null;
      ByteArrayOutputStream b = new ByteArrayOutputStream();
      try (InputStream in = c.getInputStream()) {
        byte[] x = new byte[4096];
        for (int n; (n = in.read(x)) > 0 && b.size() < 65536; ) b.write(x, 0, n);
      }
      return verified(b.toString("UTF-8"));
    } catch (IOException | RuntimeException e) {
      why[0] = e.getClass().getSimpleName();
      return null;
    } finally {
      if (c != null) c.disconnect();
    }
  }

  static String verified(String json) {
    try {
      JSONObject o = new JSONObject(json);
      String e = o.optString("email", "");
      return o.optBoolean("email_verified") && e.indexOf('@') > 0 ? e : null;
    } catch (JSONException e) {
      return null;
    }
  }

  private void finish(String email, String why) {
    signing = false;
    if (app.isDestroyed()) return;
    String owner = owner();
    if (email == null) refuse("Google did not confirm the account (" + why + "). Check your internet connection and try again.");
    else if (!owner.isEmpty() && !owner.equalsIgnoreCase(email)) refuse("This app belongs to " + hidden(owner) + ". Sign in with that account.");
    else {
      try {
        if (!account.write(new JSONObject().put("owner", email).put("in", true).toString())) {
          refuse("The sign-in could not be saved on this phone.");
          return;
        }
      } catch (JSONException never) {
        return;
      }
      settings.edit().putBoolean("owned", true).putBoolean("out", false).apply();
      enter();
      host.changed();
    }
  }

  static String hidden(String email) {
    int at = email.indexOf('@');
    return at < 1 ? "another account" : email.charAt(0) + "•••" + email.substring(at);
  }

  void signOut() {
    String o = owner();
    if (o.isEmpty()) return;
    try {
      if (!account.write(new JSONObject().put("owner", o).put("in", false).toString())) return;
    } catch (JSONException never) {
      return;
    }
    settings.edit().putBoolean("out", true).apply(); // widgets go blank too
    Widget.drawAll(app, false);
    open = false;
    signInAgain(null);
  }

  void setLock(boolean on) {
    if (on && !keys().isDeviceSecure()) say("Set a PIN, pattern or fingerprint in your phone's settings first.");
    else settings.edit().putBoolean("lock", on).apply();
    host.changed();
  }

  void setPrivate(boolean on) {
    settings.edit().putBoolean("private", on).apply();
    applyPrivate();
    host.changed();
  }

  private void applyPrivate() {
    if (settings.getBoolean("private", false)) app.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
    else app.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
  }

  String about() {
    try {
      return new JSONObject().put("email", signedIn() ? owner() : "").put("lock", lockOn()).put("canLock", keys().isDeviceSecure()).put("private", settings.getBoolean("private", false)).toString();
    } catch (JSONException never) {
      return "{}";
    }
  }

  private int dp(int n) {
    return Math.round(n * app.getResources().getDisplayMetrics().density);
  }

  private void show(String title, String text, String yes, Runnable onYes, String no, Runnable onNo) {
    cover.removeAllViews();
    TextView t = new TextView(app);
    t.setText(title);
    t.setTextSize(26);
    t.setTextColor(0xFFF5F5F5);
    t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    t.setGravity(Gravity.CENTER);
    cover.addView(t, row(0));
    TextView m = new TextView(app);
    m.setText(text);
    m.setTextSize(16);
    m.setLineSpacing(0, 1.25f);
    m.setTextColor(0xFFB4B8BD);
    m.setGravity(Gravity.CENTER);
    cover.addView(m, row(14));
    cover.addView(button(yes, onYes, true), row(28));
    if (no != null) cover.addView(button(no, onNo, false), row(12));
    cover.setVisibility(View.VISIBLE);
  }

  private LinearLayout.LayoutParams row(int top) {
    LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(Math.min(dp(400), app.getResources().getDisplayMetrics().widthPixels - dp(56)), LinearLayout.LayoutParams.WRAP_CONTENT);
    p.topMargin = dp(top);
    return p;
  }

  private Button button(String label, final Runnable r, boolean main) {
    Button b = new Button(app);
    b.setText(label);
    b.setAllCaps(false);
    b.setTextSize(17);
    b.setMinHeight(dp(52));
    b.setStateListAnimator(null);
    b.setTextColor(main ? 0xFF101113 : 0xFFF5F5F5);
    GradientDrawable g = new GradientDrawable();
    g.setCornerRadius(dp(12));
    g.setColor(main ? 0xFFFF4F00 : 0xFF101113);
    if (!main) g.setStroke(dp(1), 0xFF6D7279);
    b.setBackground(g);
    b.setOnClickListener(new View.OnClickListener() {
      @Override
      public void onClick(View v) {
        r.run();
      }
    });
    return b;
  }
}
