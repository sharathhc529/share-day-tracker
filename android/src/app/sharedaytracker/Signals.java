package app.sharedaytracker;

/**
 * The up, neutral or down signal, worked out the same way as build() in index.html. Keep the two
 * in step: the widget and the app must agree.
 */
class Signals {
  final double[] price;
  final int signal;

  /** Each row is minute from 9:15, open, high, low, close, volume; oldest first. */
  Signals(double[][] c) {
    int n = (int) c[c.length - 1][0] + 1;
    double[] p = new double[n], h = new double[n], l = new double[n], b = new double[n], s = new double[n];
    double open = c[0][1];
    for (int i = 0, k = 0; i < n; i++) {
      if ((int) c[k][0] != i) {
        p[i] = h[i] = l[i] = i > 0 ? p[i - 1] : open; // no trades in this minute
        continue;
      }
      double[] x = c[k++];
      h[i] = x[2];
      l[i] = x[3];
      p[i] = x[4];
      b[i] = Math.floor((x[2] > x[3] ? x[5] * (x[4] - x[3]) / (x[2] - x[3]) : x[5] / 2) + 0.5);
      s[i] = x[5] - b[i];
    }
    price = p;
    signal = signal(open, p, h, l, b, s);
  }

  private static int sign(double v, double k) {
    return v > k ? 1 : v < -k ? -1 : 0;
  }

  private static int signal(double open, double[] p, double[] h, double[] l, double[] b, double[] s) {
    int n = p.length, dir = 1, conf = 0, run = 0, last = 0;
    double pv = 0, v = 0, e1 = p[0], e2 = p[0], atr = 0, up = 0, down = 0, gain = 0, loss = 0;
    double[] cb = new double[n + 1], cs = new double[n + 1];
    for (int i = 0; i < n; i++) {
      double vol = b[i] + s[i], x = p[i], pc = i > 0 ? p[i - 1] : x;
      pv += x * vol;
      v += vol;
      cb[i + 1] = cb[i] + b[i];
      cs[i + 1] = cs[i] + s[i];
      e1 += (x - e1) * 2 / 16;
      e2 += (x - e2) * 2 / 46;

      double band = 0; // where the price sits between the Bollinger middle (0) and edge (1)
      if (i >= 19) {
        double a = 0, q = 0;
        for (int j = i - 19; j <= i; j++) a += p[j];
        a /= 20;
        for (int j = i - 19; j <= i; j++) q += (p[j] - a) * (p[j] - a);
        q = 2 * Math.sqrt(q / 20);
        band = q == 0 ? 0 : (x - a) / q;
      }

      double tr = Math.max(h[i] - l[i], Math.max(Math.abs(h[i] - pc), Math.abs(l[i] - pc)));
      atr = i < 10 ? (atr * i + tr) / (i + 1) : (atr * 9 + tr) / 10;
      int trend = 0;
      if (i >= 9) {
        double mid = (h[i] + l[i]) / 2, nu = mid + 3 * atr, nd = mid - 3 * atr;
        if (i == 9) {
          up = nu;
          down = nd;
          dir = x >= open ? 1 : -1;
        } else {
          up = nu < up || pc > up ? nu : up;
          down = nd > down || pc < down ? nd : down;
          if (dir > 0 && x < down) dir = -1;
          else if (dir < 0 && x > up) dir = 1;
        }
        trend = dir;
      }

      double d = x - pc, g = Math.max(d, 0), f = Math.max(-d, 0);
      if (i > 0 && i <= 14) {
        gain += g / 14;
        loss += f / 14;
      } else if (i > 0) {
        gain = (gain * 13 + g) / 14;
        loss = (loss * 13 + f) / 14;
      }
      double rsi = i < 14 || gain + loss == 0 ? 50 : 100 * gain / (gain + loss);

      int from = Math.max(0, i - 29);
      double buy = cb[i + 1] - cb[from], sell = cs[i + 1] - cs[from], share = buy + sell > 0 ? 100 * buy / (buy + sell) : 50;
      double vw = v > 0 ? pv / v : x;
      int raw = sign(sign((e1 / e2 - 1) * 100, .08) + sign((x / vw - 1) * 100, .15) + sign(rsi - 50, 5) + sign(share - 50, 2) + trend + sign(band, .25), 2);
      run = raw == last ? run + 1 : 1;
      last = raw;
      if (run >= 5) conf = raw;
    }
    return conf;
  }
}
