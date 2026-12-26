package app.sharedaytracker;

import android.app.Activity;
import android.appwidget.AppWidgetManager;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;

/** The setup screen for one widget: what it shows, which shares, and how it looks. */
public class WidgetSetup extends Activity {
  private static final String[] TYPES = {"list", "one", "held"};
  private static final String[] TYPE_NAMES = {"My shares: price, change and signal", "One share, with today's graph", "Shares I hold: gain or loss"};
  private static final String[] LOOKS = {"Match my phone", "Dark", "Light"};
  private int id, type;
  private Widget.Setup setup;
  private final List<CheckBox> boxes = new ArrayList<CheckBox>();
  private TextView sharesTitle;
  private CheckBox hide;

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    id = getIntent().getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID);
    setResult(RESULT_CANCELED, new Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id));
    boolean mine = false;
    for (int x : Widget.ids(this)) mine |= x == id;
    if (!mine && !AppWidgetManager.ACTION_APPWIDGET_CONFIGURE.equals(getIntent().getAction()) || id == AppWidgetManager.INVALID_APPWIDGET_ID) {
      finish();
      return;
    }
    if (Widget.signedOut(this)) {
      Toast.makeText(this, "Sign in to the app first.", Toast.LENGTH_LONG).show();
      finish();
      return;
    }
    setup = Widget.Setup.of(this, id);

    LinearLayout page = new LinearLayout(this);
    page.setOrientation(LinearLayout.VERTICAL);
    page.setPadding(dp(20), dp(20), dp(20), dp(28));
    text(page, "Set up the widget", 26, 0xFFF5F5F5, 0);

    text(page, "What it shows", 15, 0xFFB4B8BD, 20);
    for (int i = 0; i < TYPES.length; i++) if (TYPES[i].equals(setup.type)) type = i;
    page.addView(choices(TYPE_NAMES, type, new Pick() {
      @Override
      public void picked(int i) {
        type = i;
        if (i == 1) keepOne(null);
        layout();
      }
    }));

    sharesTitle = text(page, "", 15, 0xFFB4B8BD, 20);
    List<String> names = WidgetData.followed(new Files(getFilesDir()));
    for (String s : setup.shares) if (!names.contains(s)) names.add(s);
    for (final String s : names) {
      final CheckBox b = new CheckBox(this);
      b.setText(s);
      style(b);
      b.setChecked(setup.shares.isEmpty() ? type != 1 : setup.shares.contains(s));
      b.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
        @Override
        public void onCheckedChanged(CompoundButton v, boolean on) {
          if (on && type == 1) keepOne(b);
        }
      });
      boxes.add(b);
      page.addView(b);
    }

    text(page, "Look", 15, 0xFFB4B8BD, 20);
    page.addView(choices(LOOKS, setup.look, new Pick() {
      @Override
      public void picked(int i) {
        setup.look = i;
      }
    }));
    hide = new CheckBox(this);
    hide.setText("Hide rupee amounts, show only percentages");
    style(hide);
    hide.setChecked(setup.hide);
    page.addView(hide);
    text(page, "Anyone who can see your home screen can see this widget, even when the app itself is locked. Prices update about every 15 minutes while the exchange is open; tap the round arrow for the latest.", 14, 0xFFB4B8BD, 16);

    Button save = new Button(this);
    save.setText("Save");
    save.setAllCaps(false);
    save.setTextSize(18);
    save.setTextColor(0xFF101113);
    save.setBackgroundResource(R.drawable.button);
    LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(54));
    p.topMargin = dp(20);
    page.addView(save, p);
    save.setOnClickListener(new View.OnClickListener() {
      @Override
      public void onClick(View v) {
        save();
      }
    });
    layout();
    ScrollView scroll = new ScrollView(this);
    scroll.setBackgroundColor(0xFF101113);
    scroll.setFitsSystemWindows(true);
    scroll.addView(page);
    setContentView(scroll);
  }

  private void save() {
    setup.type = TYPES[type];
    setup.hide = hide.isChecked();
    List<String> on = new ArrayList<String>();
    for (CheckBox b : boxes) if (b.isChecked()) on.add(b.getText().toString());
    if (type != 2 && on.isEmpty()) {
      Toast.makeText(this, type == 1 ? "Choose a share." : "Choose at least one share.", Toast.LENGTH_SHORT).show();
      return;
    }
    setup.shares = type == 0 && on.size() == boxes.size() ? new ArrayList<String>() : on; // all ticked: follow the app's list
    setup.save(this, id);
    Widget.draw(this, id, true);
    Widget.schedule(this);
    Widget.refreshNow(this);
    setResult(RESULT_OK, new Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id));
    finish();
  }

  /** For a one-share widget: leaves only the given box ticked, or the first one that is. */
  private void keepOne(CheckBox keep) {
    for (CheckBox b : boxes) {
      if (keep == null && b.isChecked()) keep = b;
      else if (b != keep) b.setChecked(false);
    }
    if (keep == null && !boxes.isEmpty()) boxes.get(0).setChecked(true);
  }

  private void layout() {
    int shares = type == 2 ? View.GONE : View.VISIBLE;
    sharesTitle.setText(type == 1 ? "Which share" : "Which shares");
    sharesTitle.setVisibility(shares);
    for (CheckBox b : boxes) b.setVisibility(shares);
    if (hide != null) hide.setVisibility(type == 2 ? View.VISIBLE : View.GONE);
  }

  private interface Pick {
    void picked(int i);
  }

  private RadioGroup choices(String[] names, int now, final Pick pick) {
    RadioGroup g = new RadioGroup(this);
    for (int i = 0; i < names.length; i++) {
      RadioButton b = new RadioButton(this);
      b.setId(i + 1);
      b.setText(names[i]);
      style(b);
      g.addView(b);
    }
    g.check(now + 1);
    g.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
      @Override
      public void onCheckedChanged(RadioGroup group, int i) {
        if (i > 0) pick.picked(i - 1);
      }
    });
    return g;
  }

  private void style(CompoundButton b) {
    b.setTextSize(17);
    b.setTextColor(0xFFF5F5F5);
    b.setMinHeight(dp(48));
  }

  private TextView text(LinearLayout page, String s, int size, int colour, int top) {
    TextView t = new TextView(this);
    t.setText(s);
    t.setTextSize(size);
    t.setTextColor(colour);
    LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    p.topMargin = dp(top);
    page.addView(t, p);
    return t;
  }

  private int dp(int n) {
    return Math.round(n * getResources().getDisplayMetrics().density);
  }
}
