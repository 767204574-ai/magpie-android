package com.magpie.android;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * App 层「用量日志按时间归档」（不编译内核实现）。
 *
 * <p>原理：内核所有读取方都会把 data/usage-archive/usage-00000N.jsonl(.gz)
 * 按编号顺序连同 data/usage.jsonl 当成同一份日志。因此把 usage.jsonl 里早于
 * 保留天数（默认 7 天）的完整行切出来，写成 usage-archive 里编号最大的下一个
 * plain 分片（不直接 gzip，内核下次轮转会自己压成带合法头的 .gz），剩下的行
 * 原子写回 usage.jsonl。统计「30 天 / 全部」照样读得到，历史一条不删。
 *
 * <p>安全约定：
 * <ul>
 *   <li>必须先停网关并等端口关闭（GatewayService.stop 会写 gateway.off 防外部守护拉起）；</li>
 *   <li>全程先写 .tmp 临时文件，原 usage.jsonl 在新文件完整落盘前绝不删改；</li>
 *   <li>解析不到时间的行留在原 usage.jsonl，不挪动；</li>
 *   <li>完成后删掉 cache/log-v1.bin、cache/page-v1.json 让内核索引重建。</li>
 * </ul>
 */
final class UsageArchive {

    private static final String PREF = "usage_archive";
    private static final String K_KEEP_DAYS = "keep_days";
    private static final String K_AUTO = "auto_enabled";
    private static final String K_AUTO_INTERVAL = "auto_interval_days";
    private static final String K_AUTO_ANCHOR = "auto_cycle_anchor";
    private static final String K_LAST_AUTO = "last_auto_archive_ts";

    private static final long DAY_MS = 86_400_000L;
    private static final int MAX_INTERVAL_DAYS = 730;

    private UsageArchive() {
    }

    private static SharedPreferences sp(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    static int keepDays(Context ctx) {
        int d = sp(ctx).getInt(K_KEEP_DAYS, 7);
        return d >= 1 && d <= 365 ? d : 7;
    }

    static void setKeepDays(Context ctx, int d) {
        // 先取「按旧保留天数算出来的有效间隔」，避免把默认/未保存的间隔误改成很小的值
        int cur = autoIntervalDays(ctx);
        d = Math.max(1, Math.min(365, d));
        if (cur <= d) {
            cur = Math.min(MAX_INTERVAL_DAYS, d + 1);
        }
        sp(ctx).edit().putInt(K_KEEP_DAYS, d).putInt(K_AUTO_INTERVAL, cur).apply();
    }

    static boolean autoEnabled(Context ctx) {
        return sp(ctx).getBoolean(K_AUTO, false);
    }

    static void setAutoEnabled(Context ctx, boolean on) {
        SharedPreferences.Editor ed = sp(ctx).edit().putBoolean(K_AUTO, on);
        if (!on) {
            ed.remove(K_AUTO_ANCHOR);
        }
        ed.apply();
    }

    /** 自动归档间隔（天）：必须大于保留天数，默认取保留天数 + 1（上限 730）。 */
    static int autoIntervalDays(Context ctx) {
        int n = keepDays(ctx);
        int d = sp(ctx).getInt(K_AUTO_INTERVAL, 0);
        if (d <= n) {
            d = Math.min(MAX_INTERVAL_DAYS, n + 1);
        }
        if (d > MAX_INTERVAL_DAYS) {
            d = MAX_INTERVAL_DAYS;
        }
        return d;
    }

    /** 设置自动归档间隔；不满足「大于保留天数」或超过上限时返回 false。 */
    static boolean setAutoIntervalDays(Context ctx, int d) {
        if (d <= keepDays(ctx) || d > MAX_INTERVAL_DAYS) {
            return false;
        }
        sp(ctx).edit().putInt(K_AUTO_INTERVAL, d).apply();
        return true;
    }

    /** 上次真正执行过自动归档（且确实移了数据）的时间。手动归档不更新它。 */
    static long lastAutoArchiveTs(Context ctx) {
        return sp(ctx).getLong(K_LAST_AUTO, 0L);
    }

    /** 开启自动归档或刚完成一次自动归档时，记录本周期起点。 */
    static void markAutoCycleStart(Context ctx) {
        sp(ctx).edit().putLong(K_AUTO_ANCHOR, System.currentTimeMillis()).apply();
    }

    /** 下次可自动归档的时间（周期起点 + 间隔）；未开启返回 0。 */
    static long nextAutoDueTs(Context ctx) {
        if (!autoEnabled(ctx)) {
            return 0L;
        }
        long anchor = sp(ctx).getLong(K_AUTO_ANCHOR, 0L);
        if (anchor <= 0) {
            return System.currentTimeMillis();
        }
        return anchor + (long) autoIntervalDays(ctx) * DAY_MS;
    }

    // ==================================================================
    // 扫描（只读，不停网关）
    // ==================================================================

    static final class Info {
        long activeBytes;          // usage.jsonl 总大小
        long cutoffBytes;          // 早于保留天数、将被移走的字节数
        int partCount;             // usage-archive 现有分片数（plain 与 gz 算 1 个编号）
        long partsBytes;           // usage-archive 现有总字节数（plain 大小）
        long archiveSizeOnDisk;    // 目录下文件实际占用大小（含 gz）
        long earliestMs;           // 活跃文件中最早的完整记录时间（0=未知）
        String oldestCutoffDay;    // 截止日字符串（比如 12-20）
    }

    static Info scan(Context ctx, int keepDays) {
        Info inf = new Info();
        File dataDir = GatewayService.dataDir(ctx);
        File active = new File(dataDir, "usage.jsonl");
        inf.activeBytes = active.isFile() ? active.length() : 0;

        File adir = new File(dataDir, "usage-archive");
        File[] af = adir.isDirectory() ? adir.listFiles() : null;
        java.util.HashSet<Integer> nums = new java.util.HashSet<>();
        if (af != null) {
            for (File f : af) {
                if (!f.isFile()) continue;
                inf.archiveSizeOnDisk += f.length();
                String n = f.getName();
                if (n.startsWith("usage-") && (n.endsWith(".jsonl") || n.endsWith(".jsonl.gz"))) {
                    String num = n.substring(6, n.length() - (n.endsWith(".gz") ? 9 : 6));
                    try {
                        nums.add(Integer.parseInt(num));
                    } catch (Exception ignored) {
                    }
                    if (!n.endsWith(".gz")) inf.partsBytes += f.length();
                }
            }
        }
        inf.partCount = nums.size();

        long cutoff = System.currentTimeMillis() - (long) keepDays * DAY_MS;
        inf.oldestCutoffDay = new java.text.SimpleDateFormat("MM-dd", java.util.Locale.US)
                .format(new java.util.Date(cutoff));
        if (active.isFile() && inf.activeBytes > 0) {
            long lines = 0, oldBytes = 0;
            BufferedReader br = null;
            try {
                br = new BufferedReader(new InputStreamReader(
                        new BufferedInputStream(new FileInputStream(active), 64 * 1024), "UTF-8"));
                String line;
                while ((line = br.readLine()) != null) {
                    lines++;
                    long ts = CacheCleaner.parseLineTime(line);
                    if (ts > 0) {
                        if (inf.earliestMs == 0 || ts < inf.earliestMs) inf.earliestMs = ts;
                        if (ts < cutoff) oldBytes += line.getBytes(StandardCharsets.UTF_8).length + 1;
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (br != null) try { br.close(); } catch (Exception ignored) {}
            }
            inf.cutoffBytes = oldBytes;
        }
        return inf;
    }

    // ==================================================================
    // 归档执行
    // ==================================================================

    interface Callback {
        void done(boolean ok, String message, long movedBytes);
    }

    /** 手动或自动统一执行入口（内部自开后台线程）。 */
    static void runArchive(final Activity act, final int keepDays, final boolean isAuto, final Callback cb) {
        new Thread(() -> {
            long movedBytes = 0;
            boolean ok = false;
            String msg;
            try {
                File dataDir = GatewayService.dataDir(act);
                File active = new File(dataDir, "usage.jsonl");
                if (!active.isFile()) {
                    msg = "usage.jsonl 不存在，无需归档";
                    post(cb, false, msg, 0, act);
                    return;
                }
                // 先只读检查是否有超过保留天数的旧行：没有就不停网关、不重启
                long preCutoff = System.currentTimeMillis() - (long) keepDays * DAY_MS;
                long preOld = countOldBytes(active, preCutoff);
                if (preOld <= 0) {
                    if (isAuto) {
                        sp(act).edit().putLong(K_LAST_AUTO, System.currentTimeMillis()).apply();
                    }
                    post(cb, true, "没有超过 " + keepDays + " 天的旧记录，无需归档", 0, act);
                    return;
                }

                String host = Prefs.browserHost(act);
                int gwPort = GatewayService.gatewayPort(act);
                boolean wasRunning = GatewayService.isAlive() || GatewayService.portOpen(host, gwPort);

                // 1. 先停网关并等端口释放（写 gateway.off，防外部守护拉起）
                if (wasRunning) {
                    GatewayService.stop(act);
                    for (int i = 0; i < 40; i++) {
                        if (!GatewayService.portOpen(host, gwPort)) break;
                        try { Thread.sleep(200); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                    }
                    try { Thread.sleep(300); } catch (InterruptedException ignored) {}
                }

                long cutoff = System.currentTimeMillis() - (long) keepDays * DAY_MS;
                File oldTmp = new File(dataDir, "usage-archive-old.tmp");
                File keepTmp = new File(dataDir, "usage-archive-keep.tmp");
                //noinspection ResultOfMethodCallIgnored
                oldTmp.delete();
                //noinspection ResultOfMethodCallIgnored
                keepTmp.delete();

                int movedLines = 0;
                int keptLines = 0;
                boolean ioOk = false;
                BufferedReader br = null;
                OutputStream oldOut = null, keepOut = null;
                try {
                    br = new BufferedReader(new InputStreamReader(
                            new BufferedInputStream(new FileInputStream(active), 64 * 1024), "UTF-8"));
                    oldOut = new BufferedOutputStream(new FileOutputStream(oldTmp), 64 * 1024);
                    keepOut = new BufferedOutputStream(new FileOutputStream(keepTmp), 64 * 1024);
                    byte[] nl = {'\n'};
                    String line;
                    while ((line = br.readLine()) != null) {
                        byte[] b = line.getBytes(StandardCharsets.UTF_8);
                        long ts = CacheCleaner.parseLineTime(line);
                        if (ts > 0 && ts < cutoff) {
                            oldOut.write(b);
                            oldOut.write(nl);
                            movedBytes += b.length + 1;
                            movedLines++;
                        } else {
                            keepOut.write(b);
                            keepOut.write(nl);
                            keptLines++;
                        }
                    }
                    oldOut.flush();
                    keepOut.flush();
                    ioOk = true;
                } catch (Throwable t) {
                    ioOk = false;
                } finally {
                    try { if (br != null) br.close(); } catch (Exception ignored) {}
                    try { if (oldOut != null) oldOut.close(); } catch (Exception ignored) {}
                    try { if (keepOut != null) keepOut.close(); } catch (Exception ignored) {}
                }

                if (!ioOk) {
                    //noinspection ResultOfMethodCallIgnored
                    oldTmp.delete();
                    //noinspection ResultOfMethodCallIgnored
                    keepTmp.delete();
                    ok = false;
                    msg = "归档失败：读取原始日志出错，未改动任何文件";
                } else if (movedLines == 0 || movedBytes == 0) {
                    //noinspection ResultOfMethodCallIgnored
                    oldTmp.delete();
                    //noinspection ResultOfMethodCallIgnored
                    keepTmp.delete();
                    ok = true;
                    if (isAuto) {
                        // 开启自动归档时选择「立即归档」：即使当前没有旧数据，也算执行过一次
                        sp(act).edit().putLong(K_LAST_AUTO, System.currentTimeMillis()).apply();
                    }
                    msg = "没有超过 " + keepDays + " 天的旧记录，无需归档";
                } else {
                    // 2. 先安放归档分片（编号接最大号 + 1）
                    File adir = new File(dataDir, "usage-archive");
                    //noinspection ResultOfMethodCallIgnored
                    adir.mkdirs();
                    int n = maxPartNumber(adir) + 1;
                    File partFile = new File(adir, String.format(java.util.Locale.US, "usage-%06d.jsonl", n));
                    boolean partPlaced = renameReplace(oldTmp, partFile);
                    if (!partPlaced) {
                        //noinspection ResultOfMethodCallIgnored
                        keepTmp.delete();
                        ok = false;
                        msg = "归档失败：写入归档分片失败，原始日志未改动";
                    } else {
                        // 3. 原子替换 usage.jsonl（先把它设为 0600 权限）
                        boolean replaced = replaceActive(keepTmp, active);
                        if (!replaced) {
                            // 回滚：删掉刚建的分片，保留原始 usage.jsonl
                            //noinspection ResultOfMethodCallIgnored
                            partFile.delete();
                            //noinspection ResultOfMethodCallIgnored
                            keepTmp.delete();
                            ok = false;
                            msg = "归档失败：替换活跃日志失败，已回滚（原文件未改动）";
                        } else {
                            ok = true;
                            // 4. 清索引缓存让内核下次重建（不会少统计）
                            deleteQuiet(new File(dataDir, "cache/log-v1.bin"));
                            deleteQuiet(new File(dataDir, "cache/page-v1.json"));
                            deleteQuiet(new File(act.getCacheDir(), "usage-cache"));
                            deleteQuiet(new File(act.getCacheDir(), "page-cache"));
                            if (isAuto) {
                                // 只有自动归档真正移了数据才更新「上次自动归档」；手动归档不影响自动周期
                                sp(act).edit().putLong(K_LAST_AUTO, System.currentTimeMillis()).apply();
                            }
                            msg = (isAuto ? "已自动归档 " : "已归档 ") + human(movedBytes) + "（" + movedLines
                                    + " 条记录移入 usage-archive）\n统计仍可读到；剩余 " + keptLines + " 条保留在活跃文件";
                        }
                    }
                }

                // 5. 网关原本开着就重新拉起来
                if (wasRunning) {
                    GatewayService.restart(act);
                    if (ok && movedLines > 0) {
                        msg += "；网关已重启（约几秒恢复）";
                    } else if (ok) {
                        msg += "；网关已恢复";
                    }
                }
            } catch (Throwable t) {
                ok = false;
                msg = "归档异常中断：" + t.getClass().getSimpleName() + " " + (t.getMessage() == null ? "" : t.getMessage());
            }
            post(cb, ok, msg, ok ? movedBytes : 0, act);
        }, isAuto ? "usage-auto-archive" : "usage-manual-archive").start();
    }

    private static void post(Callback cb, boolean ok, String msg, long moved, Activity act) {
        if (cb == null) return;
        act.runOnUiThread(() -> cb.done(ok, msg, moved));
    }

    private static void deleteQuiet(File f) {
        try { if (f != null && f.exists()) f.delete(); } catch (Throwable ignored) {}
    }

    /** 只读统计 usage.jsonl 里早于 cutoff 的字节数（用于归档前判断是否需要停网关）。 */
    private static long countOldBytes(File active, long cutoff) {
        long bytes = 0;
        if (!active.isFile()) return 0;
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(
                    new BufferedInputStream(new FileInputStream(active), 64 * 1024), "UTF-8"));
            String line;
            while ((line = br.readLine()) != null) {
                long ts = CacheCleaner.parseLineTime(line);
                if (ts > 0 && ts < cutoff) {
                    bytes += line.getBytes(StandardCharsets.UTF_8).length + 1;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            try { if (br != null) br.close(); } catch (Exception ignored) {}
        }
        return bytes;
    }

    private static int maxPartNumber(File adir) {
        int max = 0;
        File[] fs = adir.isDirectory() ? adir.listFiles() : null;
        if (fs != null) {
            for (File f : fs) {
                if (!f.isFile()) continue;
                String n = f.getName();
                if (!n.startsWith("usage-")) continue;
                if (!n.endsWith(".jsonl") && !n.endsWith(".jsonl.gz")) continue;
                int end = n.endsWith(".gz") ? n.length() - 9 : n.length() - 6;
                try {
                    int v = Integer.parseInt(n.substring(6, end));
                    if (v > max) max = v;
                } catch (Exception ignored) {
                }
            }
        }
        return max;
    }

    private static boolean renameReplace(File src, File dst) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
            } else {
                if (dst.exists() && !dst.delete()) return false;
                if (!src.renameTo(dst)) return false;
            }
            dst.setReadable(true, true);
            dst.setWritable(true, true);
            return dst.isFile() && !src.exists();
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean replaceActive(File keepTmp, File active) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                Files.move(keepTmp.toPath(), active.toPath(), StandardCopyOption.REPLACE_EXISTING);
            } else {
                // 先备份原文件到 .orig，失败可恢复
                File orig = new File(active.getAbsolutePath() + ".orig");
                //noinspection ResultOfMethodCallIgnored
                orig.delete();
                if (!active.renameTo(orig)) return false;
                if (!keepTmp.renameTo(active)) {
                    orig.renameTo(active);
                    return false;
                }
                //noinspection ResultOfMethodCallIgnored
                orig.delete();
            }
            active.setReadable(true, true);
            active.setWritable(true, true);
            return active.isFile();
        } catch (Throwable t) {
            return false;
        }
    }

    static String human(long bytes) {
        if (bytes < 1024) return bytes + " B";
        double v = bytes;
        String[] u = {"KB", "MB", "GB"};
        int i = -1;
        do { v /= 1024; i++; } while (v >= 1024 && i < u.length - 1);
        return String.format(java.util.Locale.US, "%.1f %s", v, u[i]);
    }

    // ==================================================================
    // 自动归档检查（App 启动或回到前台时调一次，内部限频：24h 内最多 3 次、间隔 ≥ 30 分钟）
    // ==================================================================

    private static volatile boolean autoRunning;
    private static long lastPromptTs;

    static void autoCheckIfDue(Activity act) {
        try {
            if (!autoEnabled(act) || act == null || act.isFinishing()) return;
            if (Prefs.dashboardActive(act)) return;
            if (autoRunning) return;
            long now = System.currentTimeMillis();
            long anchor = sp(act).getLong(K_AUTO_ANCHOR, 0L);
            int interval = autoIntervalDays(act);
            // 还没到自动归档周期：连扫描都不做
            if (anchor > 0 && now < anchor + (long) interval * DAY_MS) return;

            // 本周期起点记为现在：无论这次有没有旧数据，下一个周期从今天重新算
            sp(act).edit().putLong(K_AUTO_ANCHOR, now).apply();
            final int kd = keepDays(act);
            autoRunning = true;
            new Thread(() -> {
                long cutBytes = 0;
                try {
                    File active = new File(GatewayService.dataDir(act), "usage.jsonl");
                    if (active.isFile()) {
                        long cutoff = System.currentTimeMillis() - (long) kd * DAY_MS;
                        BufferedReader br = new BufferedReader(new InputStreamReader(
                                new BufferedInputStream(new FileInputStream(active), 64 * 1024), "UTF-8"));
                        String line;
                        while ((line = br.readLine()) != null) {
                            long recTs = CacheCleaner.parseLineTime(line);
                            if (recTs > 0 && recTs < cutoff) {
                                cutBytes += line.getBytes(StandardCharsets.UTF_8).length + 1;
                            }
                        }
                        br.close();
                    }
                } catch (Throwable ignored) {
                }
                final long bytes = cutBytes;
                act.runOnUiThread(() -> {
                    if (act.isFinishing() || bytes <= 0) {
                        autoRunning = false;
                        return;
                    }
                    long n2 = System.currentTimeMillis();
                    if (n2 - lastPromptTs > 5000) {
                        lastPromptTs = n2;
                        I18n.toast(act, "自动归档：发现 " + human(bytes) + " 超过 " + kd
                                + " 天的记录，开始归档（需短暂重启网关）", android.widget.Toast.LENGTH_LONG).show();
                    }
                    autoRunning = true;
                    runArchive(act, kd, true, (ok, msg, moved) -> {
                        autoRunning = false;
                        I18n.toast(act, ok ? msg : ("自动归档未执行：" + msg), android.widget.Toast.LENGTH_LONG).show();
                    });
                });
            }, "usage-auto-scan").start();
        } catch (Throwable ignored) {
        }
    }
}
