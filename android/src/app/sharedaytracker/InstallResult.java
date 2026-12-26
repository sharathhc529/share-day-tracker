package app.sharedaytracker;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.widget.Toast;

/** Shows Android's own install question, or the download page if it fails. */
public class InstallResult extends BroadcastReceiver {
  @Override
  public void onReceive(Context c, Intent i) {
    int status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
    if (status == PackageInstaller.STATUS_SUCCESS || status == PackageInstaller.STATUS_FAILURE_ABORTED) return;
    Intent next = null;
    if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) next = (Intent) i.getParcelableExtra(Intent.EXTRA_INTENT);
    if (next == null) {
      Toast.makeText(c, "The update could not be installed here. Opening the download page.", Toast.LENGTH_LONG).show();
      next = new Intent(Intent.ACTION_VIEW, Uri.parse(Updater.PAGE));
    }
    try {
      c.startActivity(next.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    } catch (RuntimeException e) {
      Toast.makeText(c, "Android did not allow the update to open.", Toast.LENGTH_LONG).show();
    }
  }
}
