package app.sharedaytracker;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** Refreshes the widgets in the background, about every 15 minutes while the exchange is open. */
public class WidgetJob extends JobService {
  @Override
  public boolean onStartJob(final JobParameters job) {
    final Files files = new Files(getFilesDir());
    final long now = System.currentTimeMillis();
    if (Widget.ids(this).length == 0) return false;
    if (Widget.signedOut(this) || !Widget.asked(job.getJobId()) && !WidgetData.due(now, WidgetData.load(files).optLong("at"))) {
      Widget.drawAll(this, false);
      return false;
    }
    new Thread(new Runnable() {
      @Override
      public void run() {
        final Market market = new Market(getNoBackupFilesDir(), new PhoneSafe());
        try {
          WidgetData.refresh(files, new WidgetData.Source() {
            @Override
            public Market.Answer prices(String path) {
              return market.prices(path);
            }
          }, Widget.needed(WidgetJob.this, files), now);
          Widget.drawAll(WidgetJob.this, false);
        } finally {
          market.stop();
          jobFinished(job, false);
        }
      }
    }).start();
    return true;
  }

  @Override
  public boolean onStopJob(JobParameters job) {
    return false; // the next run is never far away
  }
}
