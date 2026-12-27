package com.magpie.android;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.util.HashSet;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/** Move old, complete usage records into the kernel's numbered archive without deleting history. */
final class UsageArchive {
    private static final String PREF = "usage_archive";
    private static final String K_KEEP_DAYS = "keep_days";
    private static final String K_AUTO = "auto_enabled";
    private static final String K_AUTO_INTERVAL = "auto_interval_days";
    private static final String K_AUTO_ANCHOR = "auto_cycle_anchor";
    private static final String K_LAST_AUTO = "last_auto_archive_ts";
    private static final String K_LAST_CHECK = "last_check_ts";
    private static final String K_RETRY = "retry_at";
    private static final long DAY_MS = 86_400_000L;
    private static final long RETRY_MS = 30 * 60_000L;
    private static final int MAX_INTERVAL_DAYS = 730;
    private static final AtomicBoolean autoRunning = new AtomicBoolean();

    private UsageArchive() {}

    private static SharedPreferences sp(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    private static String L(String zh, String en, Object... args) {
        return String.format(Locale.US, I18n.isEnglish() ? en : zh, args);
    }

    static int keepDays(Context ctx) {
        int d = sp(ctx).getInt(K_KEEP_DAYS, 7);
        return d >= 1 && d <= 365 ? d : 7;
    }

    static void setKeepDays(Context ctx, int d) {
        int cur = autoIntervalDays(ctx);
        d = Math.max(1, Math.min(365, d));
        sp(ctx).edit().putInt(K_KEEP_DAYS, d).putInt(K_AUTO_INTERVAL, Math.max(cur, d + 1)).apply();
    }

    static boolean autoEnabled(Context ctx) { return sp(ctx).getBoolean(K_AUTO, false); }

    static void setAutoEnabled(Context ctx, boolean on) {
        sp(ctx).edit().putBoolean(K_AUTO, on).remove(K_AUTO_ANCHOR).remove(K_RETRY).apply();
    }

    static int autoIntervalDays(Context ctx) {
        return Math.min(MAX_INTERVAL_DAYS, Math.max(keepDays(ctx) + 1, sp(ctx).getInt(K_AUTO_INTERVAL, 0)));
    }

    static boolean setAutoIntervalDays(Context ctx, int d) {
        if (d <= keepDays(ctx) || d > MAX_INTERVAL_DAYS) return false;
        sp(ctx).edit().putInt(K_AUTO_INTERVAL, d).apply();
        return true;
    }

    static long lastAutoArchiveTs(Context ctx) { return sp(ctx).getLong(K_LAST_AUTO, 0L); }
    static long lastCheckTs(Context ctx) { return sp(ctx).getLong(K_LAST_CHECK, 0L); }

    /** Only the explicit "Not now" choice starts a cycle without first checking. */
    static void markAutoCycleStart(Context ctx) {
        sp(ctx).edit().putLong(K_AUTO_ANCHOR, System.currentTimeMillis()).remove(K_RETRY).apply();
    }

    static long nextAutoDueTs(Context ctx) {
        if (!autoEnabled(ctx)) return 0;
        long retry = sp(ctx).getLong(K_RETRY, 0L);
        if (retry > 0) return retry;
        long anchor = sp(ctx).getLong(K_AUTO_ANCHOR, 0L);
        return anchor <= 0 ? 1 : anchor + (long) autoIntervalDays(ctx) * DAY_MS;
    }

    static final class Info {
        long activeBytes, cutoffBytes, archiveSizeOnDisk;
        int partCount;
    }

    static Info scan(Context ctx, int days) throws IOException {
        Info info = new Info();
        File data = GatewayService.dataDir(ctx);
        File active = new File(data, "usage.jsonl");
        info.activeBytes = active.length();
        File dir = new File(data, "usage-archive");
        if (dir.exists()) {
            File[] files = dir.listFiles();
            if (files == null) throw new IOException("Cannot list usage archive");
            HashSet<Long> ids = new HashSet<>();
            for (File f : files) {
                long id = UsageJournal.partNumber(f.getName());
                if (id > 0 && f.isFile()) { ids.add(id); info.archiveSizeOnDisk += f.length(); }
            }
            info.partCount = ids.size();
        }
        if (active.exists()) info.cutoffBytes = estimate(active, days).bytes;
        return info;
    }

    private static UsageJournal.Stats estimate(File active, int days) throws IOException {
        return UsageJournal.estimate(active, System.currentTimeMillis() - days * DAY_MS, CacheCleaner::parseLineTime);
    }

    static void syncDirectory(File directory) throws IOException {
        try {
            FileDescriptor fd = android.system.Os.open(directory.getAbsolutePath(),
                    android.system.OsConstants.O_RDONLY, 0);
            try { android.system.Os.fsync(fd); } finally { android.system.Os.close(fd); }
        } catch (android.system.ErrnoException e) {
            throw new IOException("Cannot sync " + directory.getName(), e);
        }
    }

    /** Caller holds the same maintenance lease as the startup path; never guess on mismatch. */
    static void recoverPending(File dataDir) throws IOException {
        UsageJournal.recover(dataDir, UsageArchive::syncDirectory,
                () -> invalidateCaches(dataDir, App.context()));
    }

    static boolean invalidateCaches(File data, Context ctx) {
        boolean ok = true;
        File[] caches = {new File(data, "cache/log-v1.bin"), new File(data, "cache/page-v1.json"),
                ctx == null ? null : new File(ctx.getCacheDir(), "usage-cache"),
                ctx == null ? null : new File(ctx.getCacheDir(), "page-cache")};
        for (File f : caches) {
            if (f == null) { ok = false; continue; }
            try {
                CacheCleaner.delete(f);
                if (f.exists()) ok = false;
            } catch (RuntimeException failure) { ok = false; }
        }
        if (!ok) AppTrace.add("storage", "Usage cache invalidation incomplete");
        return ok;
    }

    interface Callback { void done(boolean ok, String message, long movedBytes); }

    static void runArchive(Activity act, int days, boolean automatic, Callback cb) {
        start(act, days, automatic, false, cb);
    }

    static void autoCheckIfDue(Activity act) {
        if (act == null || act.isFinishing() || act.isDestroyed() || Prefs.dashboardActive(act)
                || !autoEnabled(act) || System.currentTimeMillis() < nextAutoDueTs(act)) return;
        start(act, keepDays(act), true, true, (ok, msg, bytes) -> {
            if (!ok || bytes > 0) I18n.toast(act, msg, android.widget.Toast.LENGTH_LONG).show();
        });
    }

    private static void start(Activity act, int days, boolean automatic, boolean scheduled, Callback cb) {
        if (automatic && !autoRunning.compareAndSet(false, true)) {
            cb.done(false, L("已有自动归档在进行。", "Auto-archiving is already in progress."), 0);
            return;
        }
        Context ctx = act.getApplicationContext();
        new Thread(() -> {
            boolean success = false;
            long moved = 0;
            String message;
            String stage = L("读取用量日志", "reading the usage log");
            try {
                File data = GatewayService.dataDir(ctx);
                File active = new File(data, "usage.jsonl");
                // No stop for a successful empty check. A pending journal always requires recovery.
                boolean pending = UsageJournal.pending(data);
                long estimate = pending || !active.exists() ? 0 : estimate(active, days).bytes;
                if (automatic && (act.isFinishing() || act.isDestroyed() || !autoEnabled(ctx)
                        || days != keepDays(ctx) || Prefs.dashboardActive(ctx))) {
                    stage = L("检查自动归档状态", "checking auto-archive settings");
                    throw new IOException("Archive cancelled");
                }
                String period = days == 1 ? "1 day" : days + " days";
                message = L("没有超过 %d 天的旧记录，无需归档。", "No records are older than %2$s. Nothing to archive.", days, period);
                if (pending || estimate > 0) {
                    if (scheduled && estimate > 0) {
                        String notice = L("自动归档：正在归档超过 %2$d 天的 %1$s 记录，网关可能短暂中断。",
                                "Auto-archiving %1$s of records older than %3$s. The gateway may pause briefly.",
                                CacheCleaner.human(estimate), days, period);
                        act.runOnUiThread(() -> {
                            if (!act.isFinishing() && !act.isDestroyed()) I18n.toast(act, notice, android.widget.Toast.LENGTH_LONG).show();
                        });
                    }
                    stage = L("等待网关停写", "waiting for the gateway to stop writing");
                    try (GatewayMaintenance lease = GatewayMaintenance.open(ctx, true)) {
                        stage = L("恢复上次归档", "recovering the previous archive");
                        recoverPending(data);
                        if (active.exists()) {
                            stage = L("写入归档分片", "writing the archive part");
                            boolean[] invalidated = {true};
                            UsageJournal.Stats result = UsageJournal.archive(data, System.currentTimeMillis() - days * DAY_MS,
                                    CacheCleaner::parseLineTime, UsageArchive::syncDirectory,
                                    () -> invalidated[0] = invalidateCaches(data, ctx));
                            moved = result.bytes;
                            if (moved > 0) {
                                message = L(automatic ? "已自动归档 %1$,d 条记录（%2$s），活跃日志保留 %3$,d 条。统计仍包含归档。"
                                                : "已归档 %1$,d 条记录（%2$s），活跃日志保留 %3$,d 条。统计仍包含归档。",
                                        (automatic ? "Auto-archived " : "Archived ") + (result.moved == 1 ? "1 record" : "%1$,d records")
                                                + " (%2$s). " + (result.kept == 1 ? "1 remains" : "%3$,d remain")
                                                + " in the active log. Statistics still include archived records.",
                                        result.moved, CacheCleaner.human(moved), result.kept);
                                if (!invalidated[0]) message += L(" 部分快照未清空。", " Some cached snapshots could not be cleared.");
                            }
                        }
                        stage = L("恢复网关状态", "restoring the gateway state");
                    }
                }
                success = true;
            } catch (Exception e) {
                AppTrace.add("storage", "archive: " + e.getClass().getSimpleName());
                if (UsageJournal.pending(GatewayService.dataDir(ctx))) {
                    message = L("归档提交未完成，已保留事务文件，需恢复后才能继续。",
                            "Archive commit is incomplete. Transaction files were preserved for recovery.");
                } else if (moved > 0) {
                    message = L("记录已归档，网关状态恢复未确认。", "Records were archived. Gateway restoration could not be confirmed.");
                } else {
                    message = L("归档未完成：%s失败。", "Archive failed while %s.", stage);
                }
            } finally {
                if (automatic) {
                    long now = System.currentTimeMillis();
                    SharedPreferences.Editor ed = sp(ctx).edit().putLong(K_LAST_CHECK, now);
                    if (moved > 0) ed.putLong(K_LAST_AUTO, now);
                    if (autoEnabled(ctx)) {
                        if (success || moved > 0) ed.putLong(K_AUTO_ANCHOR, now).remove(K_RETRY);
                        else ed.putLong(K_RETRY, now + RETRY_MS);
                    }
                    ed.apply();
                    autoRunning.set(false);
                }
            }
            final boolean ok = success;
            final long bytes = moved;
            final String text = message;
            act.runOnUiThread(() -> {
                if (!act.isFinishing() && !act.isDestroyed()) cb.done(ok, text, bytes);
            });
        }, automatic ? "usage-auto-archive" : "usage-manual-archive").start();
    }
}
