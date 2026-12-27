package com.magpie.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.io.File;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 「存储与缓存」整页（1.8.521，替代原 CacheCleaner 小窗）。
 *
 * <p>设计目标：让用户一眼看懂空间花在哪、什么是缓存、什么是内核、自动清理怎么跑：
 * <ul>
 *   <li>占用总览：缓存 + 内核与运行库 + 账号与数据 = 总占用（同源无重叠计算）；</li>
 *   <li>自动清理：开关、间隔、上次/下次时间，以及清什么/不清什么/何时触发；</li>
 *   <li>可清理的缓存：只放可再生缓存，标「自动 / 手动」，默认只勾自动项；</li>
 *   <li>历史记录：用量与脱敏记录独立成卡，先备份到 Download 再删；</li>
 *   <li>内核与运行环境：解释「内核」，列出主程序/Bun，允许手动删上一版备份 magpie.bak；</li>
 *   <li>存储明细（按文件夹）：默认折叠的高级目录树，账号配置硬保护。</li>
 * </ul>
 */
public class StorageActivity extends I18nActivity {

    private static final String PREF = "storage_cleaner_ui";
    private static final String K_LAST_INTERVAL = "last_interval_days";
    private static final String K_KEEP_DAYS = "keep_days";

    private Ui ui;
    private LinearLayout content;
    private boolean scanning;
    private boolean cleaning;

    // 勾选项与视图引用（勾选时只刷数字，不重排页面，滚动位置不动）
    private final List<CacheCleaner.Target> items = new ArrayList<>();
    private final Map<String, Boolean> selMap = new HashMap<>();
    private TextView freeTagTv;
    private TextView heroBtnTv;
    private TextView listSumTv;
    private TextView listBtnTv;
    private int keepDays = 90;
    private TextView histBtnTv;
    private TextView histCleanPreviewTv;

    // 扫描结果（同源三段，相加 = 总占用）
    private long totalAll;
    private long cacheBucket;   // data/cache 里除 bun 以外的缓存
    private long kernelBucket;  // 内核主程序 + magpie.bak + data/cache/bun
    private long dataBucket;    // data 里除 cache 外的所有数据
    private long bunDirBytes;
    private long bunCurBytes;
    private String bunCur = "";
    private long kernelBinBytes;
    private boolean kernelInApk;
    private String kernelVer = "";
    private long bakBytes;
    private long histTotal;
    private long histClean;

    // 目录树（懒加载）
    private boolean treeExpanded;
    private List<CacheCleaner.SNode> treeNodes;
    private boolean treeScanning;

    static void open(Activity act) {
        try {
            act.startActivity(new Intent(act, StorageActivity.class));
        } catch (Throwable t) {
            I18n.toast(act, "打开存储与缓存失败", android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    private static String L(String zh, String en) {
        return I18n.isEnglish() ? en : zh;
    }

    private SharedPreferences sp() {
        return getSharedPreferences(PREF, MODE_PRIVATE);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ui = new Ui(this);
        keepDays = sp().getInt(K_KEEP_DAYS, 90);

        LinearLayout root = ui.column();
        root.setBackgroundColor(ui.pageBg());
        setContentView(root);

        // 顶部栏（让出状态栏）
        LinearLayout top = ui.row();
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10));
        root.addView(top, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int topPx = insets.getSystemWindowInsetTop();
            int botPx = insets.getSystemWindowInsetBottom();
            top.setPadding(ui.dp(14), topPx + ui.dp(8), ui.dp(14), ui.dp(10));
            return insets.consumeSystemWindowInsets();
        });
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            getWindow().setStatusBarColor(ui.pageBg());
        }

        TextView back = ui.text("‹", 30, M3.PRIMARY, true);
        back.setGravity(Gravity.CENTER);
        back.setPadding(ui.dp(2), 0, ui.dp(10), ui.dp(2));
        back.setOnClickListener(v -> finish());
        top.addView(back);

        TextView title = ui.text(L("存储与缓存", "Storage & Cache"), 20, M3.ON_SURFACE, true);
        top.addView(title, ui.weight(1));

        TextView rescan = ui.pill(L("重新扫描", "Rescan"), M3.PRIMARY_CONTAINER, M3.ON_PRIMARY_CONTAINER);
        rescan.setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(6));
        rescan.setOnClickListener(v -> scanAndRender());
        top.addView(rescan);

        ScrollView sc = new ScrollView(this);
        sc.setVerticalScrollBarEnabled(false);
        content = ui.column();
        content.setPadding(ui.dp(14), ui.dp(2), ui.dp(14), ui.dp(28));
        sc.addView(content, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        slp.bottomMargin = ui.dp(6);
        root.addView(sc, slp);

        renderLoading();
        scanAndRender();
    }

    @Override
    public void onBackPressed() {
        super.onBackPressed();
    }

    // ==================================================================
    // 扫描
    // ==================================================================

    private void renderLoading() {
        content.removeAllViews();
        LinearLayout c = card();
        c.addView(ui.text(L("正在统计磁盘占用…", "Calculating storage usage…"), 14, M3.ON_SURFACE_VARIANT, false));
        content.addView(c);
    }

    private void scanAndRender() {
        if (scanning) {
            return;
        }
        scanning = true;
        final int kd = keepDays;
        new Thread(() -> {
            try {
                File dataDir = GatewayService.dataDir(this);
                File cacheDir = new File(dataDir, "cache");
                File bunDir = new File(cacheDir, "bun");
                long totalCacheDir = CacheCleaner.sizeOf(cacheDir);
                bunDirBytes = CacheCleaner.sizeOf(bunDir);
                long totalDataDir = CacheCleaner.sizeOf(dataDir);

                // 内核主程序：内置 bun 版在 nativeLibraryDir/libmagpie.so，其它在 files/magpie/magpie
                File kernelBin = new File(GatewayService.rootDir(this), "magpie");
                File libBin = GatewayService.nativeLib(this, "libmagpie.so");
                if (GatewayService.isBundledBun(this) && libBin != null) {
                    kernelInApk = true;
                    kernelBinBytes = libBin.length();
                } else {
                    kernelInApk = false;
                    kernelBinBytes = kernelBin.isFile() ? kernelBin.length()
                            : (libBin != null ? libBin.length() : 0);
                }
                File bak = new File(GatewayService.rootDir(this), "magpie.bak");
                bakBytes = bak.isFile() ? bak.length() : 0;

                // Bun 当前版本
                bunCur = readBunCurrent(bunDir);
                File curDir = new File(bunDir, bunCur);
                bunCurBytes = (!bunCur.isEmpty() && curDir.isDirectory())
                        ? CacheCleaner.sizeOf(curDir) : 0;

                // 内核版本（HTTP 读 boot.js，2ms，不执行二进制；网关未开则为空）
                kernelVer = fetchKernelVersion();

                // 同源三段（无重叠，相加 = totalDataDir + kernelBinBytes + bakBytes）
                cacheBucket = Math.max(0, totalCacheDir - bunDirBytes);
                kernelBucket = kernelBinBytes + bakBytes + bunDirBytes;
                dataBucket = Math.max(0, totalDataDir - totalCacheDir);
                totalAll = cacheBucket + kernelBucket + dataBucket;

                long[] hs = CacheCleaner.historySizes(this, kd);
                histTotal = hs[0];
                histClean = hs[1];

                List<CacheCleaner.Target> ts = CacheCleaner.targets(this, -1);
                for (CacheCleaner.Target t : ts) {
                    t.size = CacheCleaner.sizeOf(t.path);
                }
                Collections.sort(ts, (a, b) -> Long.compare(b.size, a.size));

                runOnUiThread(() -> {
                    synchronized (selMap) {
                        for (CacheCleaner.Target t : ts) {
                            String k = t.path.getAbsolutePath();
                            if (selMap.containsKey(k)) {
                                t.selected = selMap.get(k);
                            } else {
                                t.selected = t.autoClean;
                            }
                            selMap.put(k, t.selected);
                        }
                    }
                    items.clear();
                    items.addAll(ts);
                    treeNodes = null;
                    scanning = false;
                    renderAll();
                });
            } catch (Throwable t) {
                runOnUiThread(() -> {
                    scanning = false;
                    I18n.toast(this, L("扫描失败：", "Scan failed: ") + t.getMessage(), android.widget.Toast.LENGTH_SHORT).show();
                });
            }
        }, "storage-page-scan").start();
    }

    private static String readBunCurrent(File bunDir) {
        try {
            File st = new File(bunDir, "state.json");
            if (!st.isFile()) {
                return "";
            }
            byte[] b = new byte[(int) Math.min(st.length(), 4096)];
            try (java.io.FileInputStream in = new java.io.FileInputStream(st)) {
                int n = in.read(b);
                if (n <= 0) return "";
            }
            String s = new String(b, java.nio.charset.StandardCharsets.UTF_8);
            int i = s.indexOf("\"current\"");
            if (i < 0) return "";
            int q1 = s.indexOf('"', s.indexOf(':', i));
            int q2 = q1 < 0 ? -1 : s.indexOf('"', q1 + 1);
            return (q1 >= 0 && q2 > q1) ? s.substring(q1 + 1, q2) : "";
        } catch (Throwable t) {
            return "";
        }
    }

    private String fetchKernelVersion() {
        HttpURLConnection c = null;
        try {
            int webPort = GatewayService.webPort(this);
            URL u = new URL("http://127.0.0.1:" + webPort + "/boot.js");
            c = GatewayService.openLoopback(u);
            c.setConnectTimeout(600);
            c.setReadTimeout(1500);
            c.setRequestProperty("Cookie", "magpie_web_" + webPort + "=" + Prefs.webKey(this));
            if (c.getResponseCode() != 200) {
                return "";
            }
            java.io.InputStream in = c.getInputStream();
            byte[] buf = new byte[4096];
            int n = in.read(buf);
            if (n <= 0) return "";
            String s = new String(buf, 0, n, java.nio.charset.StandardCharsets.UTF_8);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"version\"\\s*:\\s*\"([^\"]+)\"").matcher(s);
            if (m.find()) {
                String v = m.group(1);
                return v.startsWith("v") ? v : "v" + v;
            }
            return "";
        } catch (Throwable t) {
            return "";
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    // ==================================================================
    // 渲染整页
    // ==================================================================

    private void renderAll() {
        content.removeAllViews();

        // 1. 总览
        LinearLayout c1 = card();
        LinearLayout r1 = ui.row();
        r1.setGravity(Gravity.BOTTOM);
        LinearLayout left1 = ui.column();
        left1.addView(ui.text(L("Magpie 总占用", "Total Magpie storage"), 11.5f, M3.ON_SURFACE_VARIANT, false));
        left1.addView(ui.text(CacheCleaner.human(totalAll), 27, M3.ON_SURFACE, true));
        r1.addView(left1, ui.weight(1));
        freeTagTv = ui.text("", 11.5f, M3.TERTIARY, true);
        freeTagTv.setBackground(ui.round(ui.col(M3.TERTIARY_CONTAINER), 999f));
        freeTagTv.setPadding(ui.dp(9), ui.dp(4), ui.dp(9), ui.dp(4));
        r1.addView(freeTagTv);
        c1.addView(r1);

        // 三段比例条
        LinearLayout bar = ui.row();
        bar.setBackground(ui.round(0xFFEEF1F8, 999f));
        bar.setClipToOutline(true);
        long sum = Math.max(1, cacheBucket + kernelBucket + dataBucket);
        int[] ws = {0xFF2F66F5, 0xFF8B5CF6, 0xFFCBD5E6};
        long[] vals = {cacheBucket, kernelBucket, dataBucket};
        for (int i = 0; i < 3; i++) {
            View seg = new View(this);
            seg.setBackgroundColor(ws[i]);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ui.dp(8), (float) vals[i] / sum);
            bar.addView(seg, lp);
        }
        c1.addView(bar, ui.matchWrap(10));

        LinearLayout leg = ui.row();
        leg.addView(ui.textColor("● " + L("缓存 ", "Cache ") + CacheCleaner.human(cacheBucket), 11, 0xFF2F66F5, true), ui.weight(1));
        leg.addView(ui.textColor("● " + L("内核与运行库 ", "Kernel ") + CacheCleaner.human(kernelBucket), 11, 0xFF7C3AED, true), ui.weight(1));
        leg.addView(ui.text("● " + L("账号与数据 ", "Data ") + CacheCleaner.human(dataBucket), 11, M3.ON_SURFACE_VARIANT, false), ui.weight(1));
        c1.addView(leg, ui.matchWrap(8));

        c1.addView(ui.text(L("三段相加＝总占用。「缓存」是可重新下载或重建的文件；「内核与运行库」是核心程序；「账号与数据」含账号配置、插件与历史记录。",
                "The three add up to the total. Cache is re-downloadable; Kernel & runtime is the core program; Accounts & data includes accounts, plugins and history."),
                11, M3.ON_SURFACE_VARIANT, false), ui.matchWrap(8));

        LinearLayout heroBtn = primaryBtn("", v -> onHeroClean());
        heroBtnTv = (TextView) heroBtn.getChildAt(0);
        c1.addView(heroBtn, btnLp(10));
        TextView heroHint = ui.text(L("只清可再生的自动类缓存，不清账号、配置和历史记录，不重启网关",
                "Only cleans auto-class re-downloadable cache; never touches accounts, config or history; no gateway restart"),
                11, M3.ON_SURFACE_VARIANT, false);
        heroHint.setGravity(Gravity.CENTER);
        c1.addView(heroHint, ui.matchWrap(5));
        content.addView(c1);

        // 2. 自动清理
        content.addView(buildAutoCard());

        // 3. 可清理的缓存
        content.addView(buildCacheListCard());

        // 4. 历史记录
        content.addView(buildHistoryCard());

        // 5. 内核与运行环境
        content.addView(buildKernelCard());

        // 6. 存储明细
        content.addView(buildTreeCard());

        updateSummaryViews();
    }

    private long autoCleanBytes() {
        long sum = 0;
        for (CacheCleaner.Target t : items) {
            if (t.autoClean && t.kind == 0) {
                sum += Math.max(0, t.size);
            }
        }
        return sum;
    }

    private long selectedCacheBytes() {
        long sum = 0;
        for (CacheCleaner.Target t : items) {
            if (t.selected && t.kind == 0) {
                sum += Math.max(0, t.size);
            }
        }
        return sum;
    }

    private void updateSummaryViews() {
        long auto = autoCleanBytes();
        long sel = selectedCacheBytes();
        int autoCnt = 0, selCnt = 0;
        for (CacheCleaner.Target t : items) {
            if (t.autoClean && t.kind == 0) autoCnt++;
            if (t.selected && t.kind == 0) selCnt++;
        }
        if (freeTagTv != null) {
            freeTagTv.setText(auto > 0 ? L("可安全释放 ", "Can free ") + CacheCleaner.human(auto) : L("缓存很干净", "Clean"));
        }
        if (heroBtnTv != null) {
            heroBtnTv.setText(auto > 0
                    ? L("一键安全清理（释放约 ", "Safe clean (free about ") + CacheCleaner.human(auto) + (I18n.isEnglish() ? ")" : "）")
                    : L("一键安全清理（当前没有自动类缓存）", "Safe clean (nothing to clean)"));
            ((View) heroBtnTv.getParent()).setEnabled(auto > 0);
            ((View) heroBtnTv.getParent()).setAlpha(auto > 0 ? 1f : 0.5f);
        }
        if (listSumTv != null) {
            listSumTv.setText(L("已勾选 ", "Selected ") + CacheCleaner.human(sel));
        }
        if (listBtnTv != null) {
            listBtnTv.setText(selCnt > 0
                    ? L("清理勾选的缓存（", "Clean selected cache (") + selCnt + L(" 项，不重启网关）", " items, no restart)")
                    : L("清理勾选的缓存（未勾选任何项）", "Clean selected cache (none selected)"));
        }
    }

    private LinearLayout buildAutoCard() {
        LinearLayout c = card();
        LinearLayout head = ui.row();
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(ui.text(L("自动清理", "Automatic cleanup"), 14.5f, M3.ON_SURFACE, true), ui.weight(1));
        final int days = CacheCleaner.intervalDays(this);
        TextView stTxt = ui.text(days > 0 ? L("已开启", "On") : L("已关闭", "Off"), 11.5f, M3.ON_SURFACE_VARIANT, false);
        stTxt.setPadding(0, 0, ui.dp(6), 0);
        head.addView(stTxt);
        Switch sw = new Switch(this);
        sw.setChecked(days > 0);
        sw.setOnCheckedChangeListener((b, on) -> {
            if (cleaning) {
                sw.setChecked(days > 0);
                return;
            }
            SharedPreferences.Editor ed = sp().edit();
            if (on) {
                int last = sp().getInt(K_LAST_INTERVAL, 7);
                if (last < 1) last = 7;
                ed.putInt(K_LAST_INTERVAL, last);
                CacheCleaner.setIntervalDays(this, last);
            } else {
                ed.putInt(K_LAST_INTERVAL, Math.max(1, days));
                CacheCleaner.setIntervalDays(this, 0);
            }
            ed.apply();
            refreshAllKeepPosition();
        });
        head.addView(sw);
        c.addView(head);

        final int curDays = days > 0 ? days : sp().getInt(K_LAST_INTERVAL, 7);
        LinearLayout segs = ui.row();
        int[] vals = {7, 14, 30, 0};
        String[] labels = {L("每 7 天", "7 days"), L("每 14 天", "14 days"), L("每 30 天", "30 days"), L("自定义", "Custom")};
        for (int i = 0; i < vals.length; i++) {
            final int v = vals[i];
            boolean on = v > 0 ? (days > 0 && days == v) : (days > 0 && days != 7 && days != 14 && days != 30);
            TextView seg = ui.text(labels[i], 11.5f, on ? M3.ON_PRIMARY : M3.ON_SURFACE_VARIANT, true);
            seg.setGravity(Gravity.CENTER);
            seg.setBackground(on ? ui.round(ui.col(M3.PRIMARY), 999f)
                    : ui.roundStroke(Color.TRANSPARENT, 999f, ui.col(M3.OUTLINE), 1f));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ui.dp(30), 1f);
            lp.leftMargin = i == 0 ? 0 : ui.dp(6);
            lp.rightMargin = 0;
            seg.setLayoutParams(lp);
            seg.setOnClickListener(x -> {
                if (v > 0) {
                    sp().edit().putInt(K_LAST_INTERVAL, v).apply();
                    CacheCleaner.setIntervalDays(this, v);
                } else {
                    showCustomIntervalDialog();
                }
                refreshAllKeepPosition();
            });
            segs.addView(seg, lp);
        }
        c.addView(segs, ui.matchWrap(8));

        String lastS = CacheCleaner.lastRun(this) == 0
                ? L("还没自动清理过", "Never")
                : new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date(CacheCleaner.lastRun(this)));
        c.addView(kvRow(L("上次自动清理", "Last automatic cleanup"), lastS));

        String nextS;
        if (days <= 0) {
            nextS = L("未开启（开启后按设定天数执行）", "Off");
        } else {
            long last = CacheCleaner.lastRun(this);
            if (last == 0) {
                nextS = L("下次网关启动时（尚未跑过）", "Next gateway start (not run yet)");
            } else {
                long dueAt = last + days * 86_400_000L;
                if (dueAt <= System.currentTimeMillis()) {
                    nextS = L("已到时间：下次网关启动时", "Due: on next gateway start");
                } else {
                    nextS = new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date(dueAt))
                            + L(" 之后的网关启动时", " (on gateway start)");
                }
            }
        }
        c.addView(kvRow(L("下次预计清理", "Next estimated cleanup"), nextS));

        c.addView(noteBox(new String[][]{
                {L("清什么", "Cleans"), "ok", L("旧版 Bun 运行库、更新下载残留、可重建的模型/插件索引、用量页快照与日志索引", "Old Bun runtimes, update leftovers, re-downloadable model/plugin indexes, usage-page snapshot indexes")},
                {L("不清什么", "Keeps"), "no", L("账号与配置、用量/脱敏记录、AI 生成图片/视频、脱敏模型、图标缓存", "Accounts & config, usage/masking history, AI images/videos, masking model, icon cache")},
                {L("何时跑", "When"), "info", L("每次网关启动时检查一次：距上次满设定天数就在后台清。不在后台定时唤醒、不重启网关。", "Checks once on each gateway start: cleans in the background once N days have passed since the last run. Never wakes in background, never restarts gateway.")}
        }));
        return c;
    }

    private void showCustomIntervalDialog() {
        final android.widget.EditText input = new android.widget.EditText(this);
        input.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        input.setHint(L("天数（1-90）", "Days (1-90)"));
        input.setText(String.valueOf(Math.max(1, CacheCleaner.intervalDays(this) > 0
                ? CacheCleaner.intervalDays(this) : sp().getInt(K_LAST_INTERVAL, 7))));
        int pad = ui.dp(20);
        LinearLayout wrap = ui.column();
        wrap.setPadding(pad, ui.dp(8), pad, 0);
        wrap.addView(input);
        new AlertDialog.Builder(this)
                .setTitle(L("自动清理间隔（天）", "Auto-cleanup interval (days)"))
                .setView(wrap)
                .setPositiveButton(L("保存", "Save"), (d, w) -> {
                    try {
                        int v = Integer.parseInt(input.getText().toString().trim());
                        v = Math.max(1, Math.min(90, v));
                        sp().edit().putInt(K_LAST_INTERVAL, v).apply();
                        CacheCleaner.setIntervalDays(this, v);
                    } catch (Exception ignored) {
                    }
                    refreshAllKeepPosition();
                })
                .setNegativeButton(L("取消", "Cancel"), null)
                .show();
    }

    private LinearLayout buildCacheListCard() {
        LinearLayout c = card();
        LinearLayout head = ui.row();
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(ui.text(L("可清理的缓存", "Cleanable cache"), 14.5f, M3.ON_SURFACE, true), ui.weight(1));
        listSumTv = ui.text("", 11.5f, M3.ON_SURFACE_VARIANT, false);
        head.addView(listSumTv);
        c.addView(head);
        c.addView(ui.text(L("「自动」属于自动清理范围、默认勾选；「手动」需要你主动勾，不参与自动清理。",
                "'Auto' items are included in auto-cleanup and pre-checked; 'Manual' items are only cleaned if you tick them."),
                11, M3.ON_SURFACE_VARIANT, false), ui.matchWrap(8));

        if (items.isEmpty()) {
            c.addView(ui.text(L("暂时没有可清理的缓存。", "No cleanable cache right now."), 12, M3.ON_SURFACE_VARIANT, false));
        }
        for (int i = 0; i < items.size(); i++) {
            final CacheCleaner.Target t = items.get(i);
            LinearLayout row = ui.row();
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, ui.dp(9), 0, ui.dp(9));

            CheckBox cb = new CheckBox(this);
            cb.setChecked(t.selected);
            row.addView(cb);

            LinearLayout mid = ui.column();
            LinearLayout titleRow = ui.row();
            titleRow.setGravity(Gravity.CENTER_VERTICAL);
            TextView name = ui.text(Zh.of(t.label), 12.5f, M3.ON_SURFACE, true);
            titleRow.addView(name);
            TextView tag = ui.text(t.autoClean ? L("自动", "Auto") : L("手动", "Manual"), 10,
                    t.autoClean ? M3.TERTIARY : M3.ON_SURFACE_VARIANT, true);
            tag.setBackground(ui.round(ui.col(t.autoClean ? M3.TERTIARY_CONTAINER : M3.SURFACE_CONTAINER_HIGH), 5f));
            tag.setPadding(ui.dp(5), ui.dp(1), ui.dp(5), ui.dp(1));
            LinearLayout.LayoutParams tlp = ui.wrap();
            tlp.leftMargin = ui.dp(6);
            tag.setLayoutParams(tlp);
            titleRow.addView(tag);
            mid.addView(titleRow);

            TextView sub = ui.text(Zh.of(t.note), 10.5f, M3.ON_SURFACE_VARIANT, false);
            sub.setLineSpacing(ui.dp(1), 1f);
            mid.addView(sub, ui.matchWrap(2));
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            mlp.leftMargin = ui.dp(6);
            mlp.rightMargin = ui.dp(6);
            row.addView(mid, mlp);

            TextView sz = ui.text(CacheCleaner.human(t.size), 12, M3.ON_SURFACE, true);
            row.addView(sz);

            View.OnClickListener toggleClick = v -> {
                t.selected = !t.selected;
                cb.setChecked(t.selected);
                synchronized (selMap) {
                    selMap.put(t.path.getAbsolutePath(), t.selected);
                }
                updateSummaryViews();
            };
            cb.setOnCheckedChangeListener(null);
            cb.setOnClickListener(v -> {
                t.selected = cb.isChecked();
                synchronized (selMap) {
                    selMap.put(t.path.getAbsolutePath(), t.selected);
                }
                updateSummaryViews();
            });
            row.setOnClickListener(toggleClick);
            c.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        LinearLayout btn = outlineBtn("", v -> onCleanSelectedCache());
        listBtnTv = (TextView) btn.getChildAt(0);
        c.addView(btn, btnLp(8));
        return c;
    }

    private void onHeroClean() {
        List<CacheCleaner.Target> picked = new ArrayList<>();
        for (CacheCleaner.Target t : items) {
            if (t.kind == 0 && t.autoClean && t.size >= 0) {
                picked.add(t);
            }
        }
        if (picked.isEmpty()) {
            I18n.toast(this, L("当前没有需要清理的自动类缓存", "No automatic cache to clean"), android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        confirmClean(picked, L("一键安全清理", "Safe cleanup"),
                L("将清理 ", "Will clean ") + picked.size() + L(" 项可再生的缓存（约 ",
                        " re-downloadable cache items (about ") + CacheCleaner.human(autoCleanBytes())
                        + L("）。\n\n不会删除账号、配置、历史记录、图标缓存，也不需要重启网关。",
                        ").\n\nAccounts, config, history and icon cache are untouched. No gateway restart."));
    }

    private void onCleanSelectedCache() {
        List<CacheCleaner.Target> picked = new ArrayList<>();
        long sum = 0;
        for (CacheCleaner.Target t : items) {
            if (t.kind == 0 && t.selected && t.size >= 0) {
                picked.add(t);
                sum += t.size;
            }
        }
        if (picked.isEmpty()) {
            I18n.toast(this, L("先勾选要清理的缓存项", "Tick at least one cache item first"), android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        confirmClean(picked, L("清理勾选的缓存", "Clean selected cache"),
                L("将清理勾选的 ", "Will clean ") + picked.size() + L(" 项（约 ", " selected items (about ")
                        + CacheCleaner.human(sum) + L("）。都是可再生文件，删后会自动重新下载或重建。",
                        "). These are re-downloadable files and will be rebuilt when needed."));
    }

    private void confirmClean(List<CacheCleaner.Target> picked, String title, String msg) {
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(msg)
                .setNegativeButton(L("取消", "Cancel"), null)
                .setPositiveButton(L("清理", "Clean"), (d, w) -> {
                    cleaning = true;
                    CacheCleaner.runCleanAsync(this, picked, summary -> {
                        cleaning = false;
                        scanAndRender();
                    });
                })
                .show();
    }

    private LinearLayout buildHistoryCard() {
        LinearLayout c = card();
        LinearLayout head = ui.row();
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(ui.text(L("用量与脱敏历史记录", "Usage & masking history"), 14.5f, M3.ON_SURFACE, true), ui.weight(1));
        head.addView(ui.text(CacheCleaner.human(histTotal), 12, M3.ON_SURFACE_VARIANT, true));
        c.addView(head);
        c.addView(ui.text(L("这是「用量」和「脱敏」页用来统计历史的数据，不是缓存，自动清理永远不会碰它。清掉更早的日期只会让更早的历史统计不再显示。",
                "Used by the Usage and Masking pages for historical stats — not cache, never touched by auto-cleanup. Removing older dates only removes older stats."),
                11, M3.ON_SURFACE_VARIANT, false), ui.matchWrap(8));

        TextView keepLabel = ui.text(L("只保留最近", "Keep only the last"), 11.5f, M3.ON_SURFACE, true);
        c.addView(keepLabel, ui.matchWrap(6));

        LinearLayout segs = ui.row();
        int[] vals = {7, 30, 90, 0};
        String[] labels = {L("7 天", "7 days"), L("30 天", "30 days"), L("90 天", "90 days"), L("不清", "Keep all")};
        for (int i = 0; i < vals.length; i++) {
            final int v = vals[i];
            boolean on = keepDays == v;
            TextView seg = ui.text(labels[i], 11.5f, on ? M3.ON_PRIMARY : M3.ON_SURFACE_VARIANT, true);
            seg.setGravity(Gravity.CENTER);
            seg.setBackground(on ? ui.round(ui.col(M3.PRIMARY), 999f)
                    : ui.roundStroke(Color.TRANSPARENT, 999f, ui.col(M3.OUTLINE), 1f));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ui.dp(30), 1f);
            if (i > 0) lp.leftMargin = ui.dp(6);
            seg.setLayoutParams(lp);
            seg.setOnClickListener(x -> {
                keepDays = v;
                sp().edit().putInt(K_KEEP_DAYS, v).apply();
                refreshAllKeepPosition();
            });
            segs.addView(seg, lp);
        }
        c.addView(segs);

        histCleanPreviewTv = ui.text(keepDays > 0
                ? L("按当前选择，约可清理更早的历史记录 ", "With this choice, about ")
                    + CacheCleaner.human(histClean)
                : L("当前选择不清任何历史记录", "No history will be removed"),
                11, M3.ON_SURFACE_VARIANT, false);
        c.addView(histCleanPreviewTv, ui.matchWrap(2));

        c.addView(noteBox(new String[][]{
                {L("安全", "Safe"), "ok", L("先把要删的旧记录复制到 Download/magpie-backup/，备份成功后才删原文件；备份失败则保留原文件。",
                        "Copies old records to Download/magpie-backup/ first and only deletes originals after backup succeeds; on failure originals are kept.")},
                {L("注意", "Note"), "warn", L("裁剪用量记录需要短暂重启网关（约几秒）；只清脱敏记录不需要重启。",
                        "Trimming usage logs briefly restarts the gateway (a few seconds); trimming masking history does not.")}
        }));

        String btnText = keepDays > 0
                ? L("备份并清理 ", "Back up & clean ") + keepDays + L(" 天前的记录", " days old")
                : L("备份并清理旧记录（当前设为不清）", "Back up & clean (currently Keep all)");
        LinearLayout btn = outlineBtn(btnText, v -> {
            if (keepDays <= 0) {
                I18n.toast(this, L("已设为「不清」，请选择保留天数", "Keep all is selected — choose a number of days first"),
                        android.widget.Toast.LENGTH_SHORT).show();
                return;
            }
            List<CacheCleaner.Target> ht = CacheCleaner.historyTargets(this, keepDays);
            boolean hasUsage = false;
            for (CacheCleaner.Target t : ht) {
                if (t.kind == 1) hasUsage = true;
            }
            String extra = hasUsage
                    ? L("\n\n本次包含用量记录，执行时会短暂重启网关。", "\n\nIncludes usage logs: the gateway will briefly restart.")
                    : L("\n\n本次只清理脱敏记录，不重启网关。", "\n\nOnly masking history is cleaned; no gateway restart.");
            confirmClean(ht, L("备份并清理历史记录", "Back up & clean history"),
                    L("保留最近 ", "Keep the last ") + keepDays + L(" 天的记录，更早的会先备份到 Download/magpie-backup/ 再删除（预计释放 ",
                            " days. Older records are backed up to Download/magpie-backup/ before deletion (frees about ")
                            + CacheCleaner.human(histClean) + L("）。", ").") + extra);
        });
        histBtnTv = (TextView) btn.getChildAt(0);
        c.addView(btn, btnLp(8));
        return c;
    }

    private LinearLayout buildKernelCard() {
        LinearLayout c = card();
        LinearLayout head = ui.row();
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(ui.text(L("内核与运行环境", "Kernel & runtime"), 14.5f, M3.ON_SURFACE, true), ui.weight(1));
        TextView tag = ui.textColor(L("核心程序，不自动清", "Core program, not auto-cleaned"), 10.5f, 0xFF7444D8, true);
        tag.setBackground(ui.round(0xFFF3EDFF, 6f));
        tag.setPadding(ui.dp(6), ui.dp(2), ui.dp(6), ui.dp(2));
        head.addView(tag);
        c.addView(head);

        LinearLayout hero = ui.row();
        hero.setGravity(Gravity.CENTER_VERTICAL);
        hero.setBackground(ui.round(0xFFF5F2FF, 11f));
        hero.setPadding(ui.dp(10), ui.dp(10), ui.dp(10), ui.dp(10));
        TextView kIcon = ui.textColor(L("核", "K"), 14, Color.WHITE, true);
        kIcon.setGravity(Gravity.CENTER);
        kIcon.setBackground(ui.round(0xFF8B5CF6, 10f));
        LinearLayout.LayoutParams klp = new LinearLayout.LayoutParams(ui.dp(34), ui.dp(34));
        klp.rightMargin = ui.dp(10);
        kIcon.setLayoutParams(klp);
        hero.addView(kIcon);
        LinearLayout heroText = ui.column();
        heroText.addView(ui.text(L("「内核」是什么？", "What is the 'kernel'?"), 12.5f, M3.ON_SURFACE, true));
        heroText.addView(ui.text(L("Magpie 的核心程序（跑网关、模型路由、供应商与插件的本体），与 App 外壳分开更新。它是运行必需的程序，不是缓存，不能删。",
                "Magpie's core program (gateway, model routing, providers & plugins), updated separately from the app shell. Required to run — not cache, cannot be deleted."),
                11, M3.ON_SURFACE_VARIANT, false), ui.matchWrap(2));
        hero.addView(heroText, ui.weight(1));
        c.addView(hero, ui.matchWrap(8));

        String ver = kernelVer.isEmpty() ? L("未读到（网关未启动或读取中）", "Not read (gateway off)") : kernelVer;
        c.addView(kvRow(L("当前内核版本", "Current kernel version"), ver));
        String kSize = CacheCleaner.human(kernelBinBytes) + (kernelInApk ? L("（内置于安装包）", " (bundled in APK)") : "");
        c.addView(kvRow(L("内核主程序（正在使用）", "Kernel binary (active)"), kSize));
        String bunS = bunCur.isEmpty() ? L("未安装", "Not installed") : ("v" + bunCur);
        c.addView(kvRow(L("Bun 插件运行库（当前版本）", "Bun runtime (current)"), CacheCleaner.human(bunCurBytes) + " · " + bunS));

        if (bakBytes > 0) {
            View div = new View(this);
            div.setBackgroundColor(0xFFEEF1F7);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, ui.dp(1)));
            dlp.topMargin = ui.dp(8);
            c.addView(div, dlp);
            LinearLayout row = ui.row();
            row.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout mid = ui.column();
            mid.addView(ui.text(L("上一版内核备份（magpie.bak）", "Previous kernel backup (magpie.bak)"), 12.5f, M3.ON_SURFACE, true));
            mid.addView(ui.text(L("更新内核时自动留的上一版。确认当前版本稳定可删，删后不支持回退到上一版（不影响当前运行）。",
                    "Automatically saved during kernel updates. Safe to delete once current version is stable; rollback will no longer be available."),
                    10.5f, M3.ON_SURFACE_VARIANT, false), ui.matchWrap(3));
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            mlp.rightMargin = ui.dp(8);
            row.addView(mid, mlp);
            LinearLayout right = ui.column();
            TextView sz = ui.text(CacheCleaner.human(bakBytes), 12, M3.ON_SURFACE, true);
            sz.setGravity(Gravity.RIGHT);
            right.addView(sz);
            TextView del = ui.text(L("删除 ›", "Delete ›"), 11.5f, M3.PRIMARY, true);
            del.setPadding(0, ui.dp(4), 0, 0);
            del.setGravity(Gravity.RIGHT);
            del.setOnClickListener(v -> confirmDeleteBak(bakBytes));
            right.addView(del);
            row.addView(right);
            LinearLayout.LayoutParams rlp = ui.wrap();
            rlp.topMargin = ui.dp(8);
            row.setLayoutParams(rlp);
            c.addView(row);
        }
        return c;
    }

    private void confirmDeleteBak(long size) {
        new AlertDialog.Builder(this)
                .setTitle(L("删除上一版内核备份？", "Delete previous kernel backup?"))
                .setMessage(L("将删除 magpie.bak（约 ", "Deletes magpie.bak (about ") + CacheCleaner.human(size)
                        + L("）。当前正在运行的内核不受影响，但以后不能回退到上一版内核。确定删除？",
                        "). The running kernel is unaffected, but rollback to the previous kernel won't be possible. Delete?"))
                .setNegativeButton(L("取消", "Cancel"), null)
                .setPositiveButton(L("删除", "Delete"), (d, w) -> new Thread(() -> {
                    File bak = new File(GatewayService.rootDir(this), "magpie.bak");
                    CacheCleaner.delete(bak);
                    runOnUiThread(() -> {
                        I18n.toast(this, L("已删除内核备份", "Kernel backup deleted"), android.widget.Toast.LENGTH_SHORT).show();
                        scanAndRender();
                    });
                }, "storage-del-bak").start())
                .show();
    }

    private LinearLayout buildTreeCard() {
        LinearLayout c = card();
        LinearLayout head = ui.row();
        head.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout left = ui.column();
        left.addView(ui.text(L("存储明细（按文件夹）", "Storage breakdown (folders)"), 13.5f, M3.ON_SURFACE, true));
        left.addView(ui.text(L("高级选项：展开看每个目录占用并手动删除（账号配置强制保护不可删）",
                "Advanced: inspect folder sizes and delete manually (account config is hard-protected)"),
                10.5f, M3.ON_SURFACE_VARIANT, false), ui.matchWrap(3));
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        llp.rightMargin = ui.dp(8);
        head.addView(left, llp);
        TextView arrow = ui.text(treeExpanded ? L("收起 ‹", "Hide ‹") : L("展开 ›", "Expand ›"), 12, M3.PRIMARY, true);
        head.addView(arrow);
        c.addView(head);
        head.setClickable(true);
        head.setOnClickListener(v -> {
            treeExpanded = !treeExpanded;
            refreshAllKeepPosition();
        });

        if (treeExpanded) {
            LinearLayout box = ui.column();
            box.setPadding(0, ui.dp(10), 0, 0);
            c.addView(box);
            LinearLayout treeRowsBox = ui.column();
            box.addView(treeRowsBox);
            final TextView delBtn = ui.text("", 12.5f, M3.ON_PRIMARY, true);
            delBtn.setGravity(Gravity.CENTER);
            delBtn.setBackground(ui.round(ui.col(M3.PRIMARY), 10f));
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(40));
            blp.topMargin = ui.dp(8);
            box.addView(delBtn, blp);
            delBtn.setVisibility(View.GONE);
            final Runnable[] render = new Runnable[1];
            render[0] = () -> {
                treeRowsBox.removeAllViews();
                CacheCleaner.renderStorageRows(this, ui, treeRowsBox, treeNodes, 0, render[0]);
                List<CacheCleaner.SNode> sel = new ArrayList<>();
                boolean[] bak = {false};
                CacheCleaner.collectSelected(treeNodes, sel, false, bak);
                long total = 0;
                for (CacheCleaner.SNode n : sel) {
                    total += n.size;
                }
                delBtn.setVisibility(View.VISIBLE);
                delBtn.setText(L("删除选中（", "Delete selected (") + sel.size() + L(" 项，共 ", " items, ")
                        + CacheCleaner.human(total) + "）");
            };
            delBtn.setOnClickListener(v -> {
                List<CacheCleaner.SNode> sel = new ArrayList<>();
                boolean[] bak = {false};
                CacheCleaner.collectSelected(treeNodes, sel, false, bak);
                if (sel.isEmpty()) {
                    I18n.toast(this, L("先勾选要删除的目录或文件", "Select folders/files to delete first"), android.widget.Toast.LENGTH_SHORT).show();
                    return;
                }
                long total = 0;
                for (CacheCleaner.SNode n : sel) total += n.size;
                new AlertDialog.Builder(this)
                        .setTitle(L("删除选中的文件夹内容", "Delete selected items"))
                        .setMessage(L("将永久删除 ", "Will permanently delete ") + sel.size() + L(" 项，共 ",
                                " items, about ") + CacheCleaner.human(total)
                                + L("，不可恢复（受保护的账号配置文件已禁止勾选）。",
                                        " (protected account config files cannot be selected)."))
                        .setNegativeButton(L("取消", "Cancel"), null)
                        .setPositiveButton(L("删除", "Delete"), (d, w) -> new Thread(() -> {
                            long freed = 0;
                            int n = 0;
                            for (CacheCleaner.SNode node : sel) {
                                freed += CacheCleaner.deleteNode(node.file);
                                n++;
                            }
                            final long ff = freed;
                            final int fn = n;
                            runOnUiThread(() -> {
                                I18n.toast(this, L("已删除 ", "Deleted ") + fn + L(" 项，释放 ", " items, freed ")
                                        + CacheCleaner.human(ff), android.widget.Toast.LENGTH_LONG).show();
                                treeNodes = null;
                                treeScanning = false;
                                scanAndRender();
                            });
                        }, "storage-tree-del").start())
                        .show();
            });
            if (treeNodes == null) {
                treeRowsBox.addView(ui.text(L("正在扫描目录大小…", "Scanning folder sizes…"), 12, M3.ON_SURFACE_VARIANT, false));
                if (!treeScanning) {
                    treeScanning = true;
                    new Thread(() -> {
                        List<CacheCleaner.SNode> t = CacheCleaner.buildStorageTree(this, new HashMap<>());
                        runOnUiThread(() -> {
                            treeNodes = t;
                            treeScanning = false;
                            if (treeExpanded && render[0] != null && box.getParent() != null) {
                                render[0].run();
                            }
                        });
                    }, "storage-tree-scan").start();
                }
            } else {
                render[0].run();
            }
        }
        return c;
    }

    /** 重绘整页但保留 ScrollView 滚动位置。 */
    private void refreshAllKeepPosition() {
        View sc = (View) content.getParent();
        int y = sc != null ? ((ScrollView) sc).getScrollY() : 0;
        renderAll();
        content.post(() -> {
            if (content.getParent() instanceof ScrollView) {
                ((ScrollView) content.getParent()).scrollTo(0, y);
            }
        });
    }

    // ==================================================================
    // 小部件辅助
    // ==================================================================

    private LinearLayout card() {
        LinearLayout c = ui.column();
        c.setBackground(ui.round(ui.polishedCardFill(), 16f));
        int p = ui.dp(14);
        c.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = ui.dp(12);
        c.setLayoutParams(lp);
        return c;
    }

    private LinearLayout kvRow(String k, String v) {
        LinearLayout r = ui.row();
        r.setGravity(Gravity.CENTER_VERTICAL);
        TextView lk = ui.text(k, 12, M3.ON_SURFACE_VARIANT, false);
        r.addView(lk, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView rv = ui.text(v, 12, M3.ON_SURFACE, true);
        rv.setGravity(Gravity.RIGHT);
        r.addView(rv);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = ui.dp(4);
        r.setLayoutParams(rlp);
        return r;
    }

    private LinearLayout noteBox(String[][] rows) {
        LinearLayout box = ui.column();
        box.setBackground(ui.round(0xFFF4F7FF, 10f));
        int p = ui.dp(10);
        box.setPadding(p, p, p, p);
        for (int i = 0; i < rows.length; i++) {
            String[] r = rows[i];
            LinearLayout line = ui.row();
            int col;
            switch (r[1]) {
                case "ok": col = 0xFF16855A; break;
                case "no": col = 0xFFD5484F; break;
                case "warn": col = 0xFFD98A00; break;
                default: col = 0xFF2F66F5; break;
            }
            TextView tag = ui.textColor(r[0] + " ", 11.5f, col, true);
            tag.setMinWidth(ui.dp(50));
            line.addView(tag);
            TextView body = ui.text(Zh.of(r[2]), 11.5f, M3.ON_SURFACE_VARIANT, false);
            body.setLineSpacing(ui.dp(2), 1f);
            line.addView(body, ui.weight(1));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) lp.topMargin = ui.dp(5);
            box.addView(line, lp);
        }
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = ui.dp(9);
        box.setLayoutParams(blp);
        return box;
    }

    private LinearLayout primaryBtn(String text, View.OnClickListener click) {
        LinearLayout b = ui.row();
        b.setGravity(Gravity.CENTER);
        b.setBackground(ui.round(ui.col(M3.PRIMARY), 11f));
        b.setClickable(true);
        b.setFocusable(true);
        TextView t = ui.text(text, 13.5f, M3.ON_PRIMARY, true);
        b.addView(t);
        Motion.press(b);
        if (click != null) b.setOnClickListener(click);
        return b;
    }

    private LinearLayout outlineBtn(String text, View.OnClickListener click) {
        LinearLayout b = ui.row();
        b.setGravity(Gravity.CENTER);
        b.setBackground(ui.round(ui.col(M3.PRIMARY_CONTAINER), 10f));
        b.setClickable(true);
        b.setFocusable(true);
        TextView t = ui.text(text, 12.5f, M3.ON_PRIMARY_CONTAINER, true);
        b.addView(t);
        Motion.press(b, 0.985f, false);
        if (click != null) b.setOnClickListener(click);
        return b;
    }

    private LinearLayout.LayoutParams btnLp(int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(44));
        lp.topMargin = ui.dp(topDp);
        return lp;
    }
}
