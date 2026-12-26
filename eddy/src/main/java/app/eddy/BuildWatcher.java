package app.eddy;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.os.PersistableBundle;

/**
 * Follows a native build on GitHub and installs it as soon as it is ready, so the app arrives even when the
 * assistant does not come back to check (get_build_status still works, and shares the same install).
 */
public final class BuildWatcher extends JobService {
    private static final String EXTRA_APP = "app_id", EXTRA_SINCE = "since";
    private static final long FIRST_CHECK_MS = 90_000, EVERY_MS = 30_000, GIVE_UP_MS = 45 * 60_000;

    static void start(Context ctx, String appId) {
        schedule(ctx, appId, System.currentTimeMillis(), FIRST_CHECK_MS);
    }

    private static int jobId(String appId) {
        return 0x4000_0000 | (appId.hashCode() & 0x3fff_ffff);
    }

    private static void schedule(Context ctx, String appId, long since, long delayMs) {
        PersistableBundle extras = new PersistableBundle();
        extras.putString(EXTRA_APP, appId);
        extras.putLong(EXTRA_SINCE, since);
        JobInfo job = new JobInfo.Builder(jobId(appId), new ComponentName(ctx, BuildWatcher.class))
                .setMinimumLatency(delayMs)
                .setOverrideDeadline(delayMs + 30_000)
                .setExtras(extras)
                .build();
        try {
            ctx.getSystemService(JobScheduler.class).schedule(job);
        } catch (RuntimeException e) {
            Log.get(ctx).i("Build watcher not scheduled: " + e.getMessage());
        }
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        String appId = params.getExtras().getString(EXTRA_APP);
        long since = params.getExtras().getLong(EXTRA_SINCE);
        Context ctx = getApplicationContext();
        new Thread(() -> {
            boolean done;
            try {
                done = new McpServer(ctx).watchBuild(appId);
            } catch (Exception e) {
                Log.get(ctx).i("Build watcher " + appId + ": " + e.getMessage());
                done = false;
            }
            if (!done) {
                if (System.currentTimeMillis() - since < GIVE_UP_MS) schedule(ctx, appId, since, EVERY_MS);
                else Log.get(ctx).i("Build watcher " + appId + ": gave up waiting for GitHub");
            }
            jobFinished(params, false);
        }, "build-watcher").start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return false; // the next check is scheduled by the running one
    }
}
