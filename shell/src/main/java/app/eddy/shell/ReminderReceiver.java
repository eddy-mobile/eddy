package app.eddy.shell;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** A reminder's alarm went off (see {@link Powers#fire}). */
public class ReminderReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent i) {
        String id = i.getStringExtra("id");
        if (id != null) Powers.fire(ctx, id);
    }
}
