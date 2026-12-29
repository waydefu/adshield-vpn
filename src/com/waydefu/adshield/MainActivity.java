package com.waydefu.adshield;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.PersistableBundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputFilter;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.graphics.Typeface;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * AMOLED dark-mode dashboard for AdShield local DNS ad-blocker (bottom tabs: core / analytics / settings).
 */
public final class MainActivity extends Activity implements VpnStateStore.Listener {

    public static final String EXTRA_AUTO_START = "auto_start";
    private static final int REQ_VPN = 1001;
    private static final int REQ_NOTIF = 1002;
    private static final int REQ_IMPORT = 1003;
    private static final int REQ_EXPORT = 1004;
    /** Longer text would stall an EditText or overflow a clipboard transaction; a file has no such problem. */
    private static final int MAX_CLIP_CHARS = 60_000;

    private enum LogFilter { ALL, BLOCKED, ALLOWED }
    private enum ActiveTab { HOME, STATS, SETTINGS }
    private enum RankMode { DOMAINS, PROVIDERS, RULES }

    private LogFilter currentFilter = LogFilter.ALL;
    private ActiveTab activeTab = ActiveTab.HOME;
    private StatsHistoryStore.Range statsRange = StatsHistoryStore.Range.TODAY;
    private RankMode rankMode = RankMode.DOMAINS;
    private String filterProvider = null;
    private String filterCategory = null;

    private final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm:ss", Locale.US);

    private ScrollView scroll;
    private TextView statusPill;
    private TextView tabHomeBtn;
    private TextView tabStatsBtn;
    private TextView tabSettingsBtn;
    private LinearLayout homeSection;
    private LinearLayout statsSection;
    private LinearLayout settingsSection;

    private Core3dView core;
    /** Until then an unanswered start shows as "starting"; afterwards the core falls back to the real state. */
    private long startDeadlineMs;
    private static final long START_TIMEOUT_MS = 5000;
    private TextView heroHeadline;
    private TextView heroSubline;
    private TextView pauseActionBtn;

    private TextView statBlockedValue;
    private TextView statAllowedValue;
    private TextView statRatioValue;
    private TextView statRuleValue;
    private String statMetaFull = "";

    private TextView privateDnsWarning;
    private TextView modeSubtitle;
    private TextView rulesCountSubtitle;
    private TextView privacySubtitle;

    private TextView chipAll;
    private TextView chipBlocked;
    private TextView chipAllowed;
    private LinearLayout logContainer;
    private TextView emptyLogText;

    // Stats tab views (updated ONLY when statsSection is visible)
    private TextView rangeTodayChip;
    private TextView range7dChip;
    private TextView range30dChip;
    private TextView rangeAllChip;
    private TextView statsBlockedVal;
    private TextView statsAllowedVal;
    private TextView statsRatioVal;
    private TextView statsRuleVal;
    private String statsMetaFull = "";
    private LinearLayout insightRows;
    private DonutChartView providerDonut;
    private LinearLayout providerLegend;
    private DonutChartView categoryDonut;
    private LinearLayout categoryLegend;
    private TextView trendTitleText;
    private TrendBarChartView trendChart;
    private TextView rankDomChip;
    private TextView rankProvChip;
    private TextView rankRuleChip;
    private LinearLayout rankContainer;
    private Switch loggingToggleSwitch;
    private TextView statsFilterBanner;
    private LinearLayout statsLogContainer;
    private TextView statsEmptyLogText;

    private boolean suppressSwitchCallback = false;

    /** Between onStart and onStop. Log rows exist only then: 150 of them hold about 15 MB of native memory. */
    private boolean started;

    // Live-log freeze: do not rebuild rows while the finger is down or just lifted.
    private boolean logTouchActive;
    private long logFreezeUntilMs;
    private boolean logRefreshPending;
    private final Runnable unfreezeLogs = () -> {
        if (logRefreshPending
                && !LogRenderGate.shouldDefer(logTouchActive, SystemClock.uptimeMillis(), logFreezeUntilMs)) {
            logRefreshPending = false;
            refreshUi();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        BlocklistEngine.getInstance().ensureInitialized(this);
        VpnStateStore.getInstance().ensureStorageInitialized(this);
        if (savedInstanceState != null) {
            int t = savedInstanceState.getInt("activeTab", 0);
            if (t >= 0 && t < ActiveTab.values().length) activeTab = ActiveTab.values()[t];
            int r = savedInstanceState.getInt("statsRange", 0);
            if (r >= 0 && r < StatsHistoryStore.Range.values().length) statsRange = StatsHistoryStore.Range.values()[r];
            int rm = savedInstanceState.getInt("rankMode", 0);
            if (rm >= 0 && rm < RankMode.values().length) rankMode = RankMode.values()[rm];
            filterProvider = savedInstanceState.getString("filterProvider", null);
            filterCategory = savedInstanceState.getString("filterCategory", null);
        }
        buildUi();
        requestNotificationPermissionIfNeeded();
        refreshUi();

        if (getIntent() != null && getIntent().getBooleanExtra(EXTRA_AUTO_START, false)) {
            startOrRequestVpn();
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt("activeTab", activeTab.ordinal());
        outState.putInt("statsRange", statsRange.ordinal());
        outState.putInt("rankMode", rankMode.ordinal());
        if (filterProvider != null) outState.putString("filterProvider", filterProvider);
        if (filterCategory != null) outState.putString("filterCategory", filterCategory);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && intent.getBooleanExtra(EXTRA_AUTO_START, false)) {
            startOrRequestVpn();
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        VpnStateStore.getInstance().addListener(this);
        refreshUi(true); // onStop dropped the rows, so the touch freeze must not delay them
    }

    @Override
    protected void onStop() {
        VpnStateStore.getInstance().removeListener(this);
        VpnStateStore.getInstance().flushHistoryAsync();
        if (scroll != null) scroll.removeCallbacks(unfreezeLogs);
        logTouchActive = false;
        started = false;
        logContainer.removeAllViews();
        statsLogContainer.removeAllViews();
        super.onStop();
    }

    // Activity level: a clickable log row consumes ACTION_DOWN, so a ScrollView listener never sees the tap.
    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        int a = ev.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) {
            logTouchActive = true;
        } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
            logTouchActive = false;
            logFreezeUntilMs = SystemClock.uptimeMillis() + 1500;
            if (scroll != null) {
                scroll.removeCallbacks(unfreezeLogs);
                scroll.postDelayed(unfreezeLogs, 1600);
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public void onStateChanged() {
        refreshUi();
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
            }
        }
    }

    private void toggleVpn() {
        if (VpnStateStore.getInstance().isRunning()) {
            AdShieldVpnService.stopService(this);
        } else {
            startOrRequestVpn();
        }
    }

    private void startOrRequestVpn() {
        Intent prepareIntent = VpnService.prepare(this);
        if (prepareIntent != null) {
            startActivityForResult(prepareIntent, REQ_VPN);
        } else {
            startVpnService();
        }
    }

    private void startVpnService() {
        VpnStateStore.getInstance().clearLastError(); // an old error must not hide this attempt
        startDeadlineMs = SystemClock.uptimeMillis() + START_TIMEOUT_MS;
        AdShieldVpnService.startService(this);
        refreshUi();
        core.postDelayed(this::refreshUi, START_TIMEOUT_MS + 50);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_VPN) {
            if (resultCode == RESULT_OK) {
                startVpnService();
            } else {
                Toast.makeText(this, "需要允許 VPN 權限才能攔截廣告\n" + AppCopy.TOAST_VPN_DENIED, Toast.LENGTH_LONG).show();
            }
        } else if (resultCode == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            if (requestCode == REQ_IMPORT) {
                planUserListImport(() -> {
                    try (InputStream in = getContentResolver().openInputStream(uri)) {
                        if (in == null) throw new IOException("無法開啟檔案");
                        return UserLists.read(in);
                    }
                });
            } else if (requestCode == REQ_EXPORT) {
                writeUserLists(uri);
            }
        }
    }

    private void buildUi() {
        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setBackground(new LayerDrawable(new Drawable[]{new ColorDrawable(UiPalette.BG),
                glow(UiPalette.GLOW_AMBIENT, 0.5f, 0f, dp(360)),
                glow(UiPalette.GLOW_AMBIENT_2, 1f, 1f, dp(320))}));
        outer.setFitsSystemWindows(true);

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        outer.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(18), dp(20), dp(24));
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 1. Header Bar
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(header, lpMatchWrap(0, 0, 0, dp(16)));

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView appTitle = new TextView(this);
        appTitle.setText("AdShield");
        appTitle.setTextColor(UiPalette.TEXT_PRIMARY);
        appTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        appTitle.setTypeface(UiType.wordmark(this));
        titleCol.addView(appTitle);

        TextView appSub = new TextView(this);
        appSub.setText("本機低耗電 DNS 廣告攔截");
        appSub.setTextColor(UiPalette.TEXT_SECONDARY);
        appSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        titleCol.addView(appSub);
        header.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        statusPill = new TextView(this);
        statusPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        statusPill.setPadding(dp(12), dp(6), dp(12), dp(6));
        header.addView(statusPill);

        // Private DNS warning (shown on every tab when Android Private DNS hostname overrides VPN DNS)
        privateDnsWarning = new TextView(this);
        privateDnsWarning.setText("偵測到系統「私人 DNS」已開啟，會繞過本機 VPN 過濾。請在系統設定將私人 DNS 設為「關閉」（點此查看限制說明）。");
        privateDnsWarning.setTextColor(UiPalette.PAUSED);
        privateDnsWarning.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        privateDnsWarning.setPadding(dp(14), dp(10), dp(14), dp(10));
        privateDnsWarning.setMinimumHeight(dp(48));
        privateDnsWarning.setGravity(Gravity.CENTER_VERTICAL);
        privateDnsWarning.setBackground(roundRect(UiPalette.PAUSED_BG, UiPalette.PAUSED, dp(12), dp(1)));
        privateDnsWarning.setVisibility(View.GONE);
        privateDnsWarning.setOnClickListener(v -> showNoticeDialog());
        root.addView(privateDnsWarning, lpMatchWrap(0, 0, 0, dp(14)));

        homeSection = new LinearLayout(this);
        homeSection.setOrientation(LinearLayout.VERTICAL);
        root.addView(homeSection, lpMatchWrap(0, 0, 0, 0));

        // 2. Hero core (no card, sits on the background)
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setGravity(Gravity.CENTER_HORIZONTAL);
        hero.setPadding(0, dp(4), 0, dp(12));
        homeSection.addView(hero, lpMatchWrap(0, 0, 0, dp(10)));

        // The hero of the first screen: the live log starts near the bottom edge. Smaller on short or narrow screens.
        android.content.res.Configuration screen = getResources().getConfiguration();
        int coreSide = dp(Math.max(180, Math.min(300,
                Math.min(screen.screenWidthDp - 40, Math.round(screen.screenHeightDp * 0.36f)))));
        core = new Core3dView(this);
        core.setOnClickListener(v -> toggleVpn());
        LinearLayout.LayoutParams coreLp = new LinearLayout.LayoutParams(coreSide, coreSide);
        coreLp.gravity = Gravity.CENTER_HORIZONTAL;
        hero.addView(core, coreLp);

        heroHeadline = new TextView(this);
        heroHeadline.setTextColor(UiPalette.TEXT_PRIMARY);
        heroHeadline.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        heroHeadline.setTypeface(UiType.SEMIBOLD);
        heroHeadline.setGravity(Gravity.CENTER);
        hero.addView(heroHeadline, lpMatchWrap(0, dp(14), 0, dp(4)));

        heroSubline = new TextView(this);
        heroSubline.setTextColor(UiPalette.TEXT_SECONDARY);
        heroSubline.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        heroSubline.setGravity(Gravity.CENTER);
        hero.addView(heroSubline, lpMatchWrap(0, 0, 0, dp(14)));

        pauseActionBtn = new TextView(this);
        pauseActionBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        pauseActionBtn.setPadding(dp(20), 0, dp(20), 0);
        pauseActionBtn.setMinimumHeight(dp(48));
        pauseActionBtn.setGravity(Gravity.CENTER);
        pauseActionBtn.setOnClickListener(v -> {
            if (!VpnStateStore.getInstance().isRunning()) return;
            Intent svc = new Intent(this, AdShieldVpnService.class);
            if (VpnStateStore.getInstance().isPaused()) {
                svc.setAction(AdShieldVpnService.ACTION_RESUME);
            } else {
                svc.setAction(AdShieldVpnService.ACTION_PAUSE_60S);
            }
            startService(svc);
        });
        LinearLayout.LayoutParams pauseLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pauseLp.gravity = Gravity.CENTER_HORIZONTAL;
        hero.addView(pauseActionBtn, pauseLp);

        // 3. Stats bar + metadata link
        TextView[] bar = addStatBar(homeSection, dp(0));
        statBlockedValue = bar[0];
        statAllowedValue = bar[1];
        statRatioValue = bar[2];
        statRuleValue = bar[3];

        homeSection.addView(makeMetaLink(() -> statMetaFull), lpMatchWrap(0, 0, 0, dp(8)));

        // 4. Live DNS Log Card
        LinearLayout logCard = makeCard();
        logCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        homeSection.addView(logCard, lpMatchWrap(0, 0, 0, 0));

        TextView logTitle = new TextView(this);
        logTitle.setText("即時 DNS 紀錄");
        logTitle.setTextColor(UiPalette.TEXT_PRIMARY);
        logTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        logTitle.setTypeface(UiType.SEMIBOLD);
        logCard.addView(logTitle, lpMatchWrap(0, 0, 0, dp(10)));

        LinearLayout chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        logCard.addView(chipRow, lpMatchWrap(0, 0, 0, dp(10)));

        chipAll = makeFilterChip("全部", LogFilter.ALL);
        chipBlocked = makeFilterChip("已攔截", LogFilter.BLOCKED);
        chipAllowed = makeFilterChip("已放行", LogFilter.ALLOWED);
        chipRow.addView(chipAll, lpWrap(0, 0, dp(8), 0));
        chipRow.addView(chipBlocked, lpWrap(0, 0, dp(8), 0));
        chipRow.addView(chipAllowed, lpWrap(0, 0, 0, 0));

        TextView tapHint = new TextView(this);
        tapHint.setText("點網域即可加入白名單或黑名單");
        tapHint.setTextColor(UiPalette.TEXT_MUTED);
        tapHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        logCard.addView(tapHint, lpMatchWrap(0, 0, 0, dp(8)));

        logContainer = new LinearLayout(this);
        logContainer.setOrientation(LinearLayout.VERTICAL);
        logCard.addView(logContainer, lpMatchWrap(0, 0, 0, 0));

        emptyLogText = new TextView(this);
        emptyLogText.setText("開啟保護後，這裡會即時顯示過濾的網域請求");
        emptyLogText.setTextColor(UiPalette.TEXT_MUTED);
        emptyLogText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        emptyLogText.setGravity(Gravity.CENTER);
        emptyLogText.setPadding(0, dp(22), 0, dp(22));
        logCard.addView(emptyLogText);

        // Stats Tab Section (native Canvas charts, Top-10, trends, filters)
        statsSection = new LinearLayout(this);
        statsSection.setOrientation(LinearLayout.VERTICAL);
        statsSection.setVisibility(View.GONE);
        root.addView(statsSection, lpMatchWrap(0, 0, 0, 0));
        buildStatsSection();

        // Settings Tab Section
        settingsSection = new LinearLayout(this);
        settingsSection.setOrientation(LinearLayout.VERTICAL);
        settingsSection.setVisibility(View.GONE);
        root.addView(settingsSection, lpMatchWrap(0, 0, 0, 0));
        buildSettingsSection();

        // Bottom tab bar (glass; its top sheen replaces the old hairline)
        LinearLayout tabBar = new LinearLayout(this);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setBackground(glass(0, 0));
        outer.addView(tabBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        tabHomeBtn = makeNavTab("核心", R.drawable.ic_tab_core, ActiveTab.HOME);
        tabStatsBtn = makeNavTab("分析", R.drawable.ic_tab_stats, ActiveTab.STATS);
        tabSettingsBtn = makeNavTab("設定", R.drawable.ic_tab_settings, ActiveTab.SETTINGS);
        tabBar.addView(tabHomeBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tabBar.addView(tabStatsBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tabBar.addView(tabSettingsBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        setContentView(outer);
    }

    private void buildSettingsSection() {
        LinearLayout card = makeCard();
        card.setPadding(dp(16), dp(4), dp(16), dp(4));
        settingsSection.addView(card, lpMatchWrap(0, 0, 0, 0));

        modeSubtitle = new TextView(this);
        card.addView(makeSettingRow("防護範圍", modeSubtitle, makeTag("變更 ›"), v -> showScopeDialog()));
        card.addView(hairline());

        rulesCountSubtitle = new TextView(this);
        card.addView(makeSettingRow("規則、分類與黑白名單", rulesCountSubtitle, makeTag("管理 ›"),
                v -> showRulesManagerDialog()));
        card.addView(hairline());

        privacySubtitle = new TextView(this);
        card.addView(makeSettingRow("加密上游 DNS 與隱私設定", privacySubtitle, makeTag("設定 ›"),
                v -> showPrivacyUpstreamDialog()));
        card.addView(hairline());

        loggingToggleSwitch = new Switch(this);
        loggingToggleSwitch.setContentDescription("本機紀錄與歷史統計");
        loggingToggleSwitch.setOnCheckedChangeListener((btn, checked) -> {
            if (suppressSwitchCallback) return;
            VpnStateStore.getInstance().setLoggingEnabled(this, checked);
            refreshUi();
        });
        card.addView(makeSettingRow("本機紀錄與歷史統計", null, loggingToggleSwitch,
                v -> loggingToggleSwitch.toggle()));
        card.addView(hairline());

        TextView aboutSubtitle = new TextView(this);
        aboutSubtitle.setText("版本 " + versionLabel() + " · 使用聲明");
        card.addView(makeSettingRow("關於", aboutSubtitle, makeTag("查看 ›"), v -> showAboutDialog()));
    }

    private TextView makeTag(String text) {
        TextView tag = new TextView(this);
        tag.setText(text);
        tag.setTextColor(UiPalette.BRAND);
        tag.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tag.setPadding(dp(8), 0, 0, 0);
        return tag;
    }

    private View hairline() {
        View v = new View(this);
        v.setBackgroundColor(UiPalette.HAIRLINE);
        v.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        return v;
    }

    private LinearLayout makeSettingRow(String title, TextView subtitle, View trailing, View.OnClickListener click) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(56));
        row.setPadding(0, dp(8), 0, dp(8));
        row.setOnClickListener(click);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(UiPalette.TEXT_PRIMARY);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        col.addView(t);
        if (subtitle != null) {
            subtitle.setTextColor(UiPalette.TEXT_SECONDARY);
            subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            col.addView(subtitle);
        }
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(trailing);
        return row;
    }

    private TextView makeNavTab(String label, int iconRes, ActiveTab tab) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setGravity(Gravity.CENTER);
        tv.setMinimumHeight(dp(64));
        tv.setPadding(0, dp(10), 0, dp(8));
        // layer 0: selection pill (alpha toggled), layer 1: icon (tinted) — see styleNavTab
        GradientDrawable pill = roundRect(UiPalette.BRAND_DIM, 0, dp(16), 0);
        pill.setSize(dp(56), dp(30));
        LayerDrawable icon = new LayerDrawable(new Drawable[]{pill, getDrawable(iconRes).mutate()});
        icon.setLayerGravity(1, Gravity.CENTER);
        tv.setCompoundDrawablesWithIntrinsicBounds(null, icon, null, null);
        tv.setCompoundDrawablePadding(dp(4));
        tv.setOnClickListener(v -> {
            if (activeTab != tab) {
                activeTab = tab;
                scroll.scrollTo(0, 0);
                scroll.fling(0); // stops an in-flight fling that would drag the new tab back down
                refreshUi(true);
            }
        });
        return tv;
    }

    private LinearLayout statsCard() {
        LinearLayout c = makeCard();
        c.setPadding(dp(16), dp(14), dp(16), dp(14));
        return c;
    }

    private TextView cardTitle(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(UiPalette.TEXT_PRIMARY);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        t.setTypeface(UiType.SEMIBOLD);
        return t;
    }

    private TextView cardCaption(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(UiPalette.TEXT_SECONDARY);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        return t;
    }

    private void buildStatsSection() {
        // Range chips (horizontally scrollable so four 48dp chips never wrap on narrow screens)
        HorizontalScrollView rangeScroll = new HorizontalScrollView(this);
        rangeScroll.setHorizontalScrollBarEnabled(false);
        rangeScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        rangeScroll.setHorizontalFadingEdgeEnabled(true); // hints that clipped chips can scroll
        rangeScroll.setFadingEdgeLength(dp(24));
        LinearLayout rangeRow = new LinearLayout(this);
        rangeRow.setOrientation(LinearLayout.HORIZONTAL);
        rangeScroll.addView(rangeRow, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        statsSection.addView(rangeScroll, lpMatchWrap(0, 0, 0, dp(8)));

        rangeTodayChip = makeRangeChip("今日", StatsHistoryStore.Range.TODAY);
        range7dChip = makeRangeChip("近 7 日", StatsHistoryStore.Range.LAST_7_DAYS);
        range30dChip = makeRangeChip("近 30 日", StatsHistoryStore.Range.LAST_30_DAYS);
        rangeAllChip = makeRangeChip("全部保留", StatsHistoryStore.Range.ALL_TIME);
        rangeRow.addView(rangeTodayChip, lpWrap(0, 0, dp(8), 0));
        rangeRow.addView(range7dChip, lpWrap(0, 0, dp(8), 0));
        rangeRow.addView(range30dChip, lpWrap(0, 0, dp(8), 0));
        rangeRow.addView(rangeAllChip, lpWrap(0, 0, 0, 0));

        // Summary strip
        TextView[] bar = addStatBar(statsSection, 0);
        statsBlockedVal = bar[0];
        statsAllowedVal = bar[1];
        statsRatioVal = bar[2];
        statsRuleVal = bar[3];

        statsSection.addView(makeMetaLink(() -> statsMetaFull), lpMatchWrap(0, 0, 0, dp(6)));

        // Provider Donut Card
        LinearLayout provCard = statsCard();
        statsSection.addView(provCard, lpMatchWrap(0, 0, 0, dp(14)));
        provCard.addView(cardTitle("供應商分布"), lpMatchWrap(0, 0, 0, 0));
        provCard.addView(cardCaption("廣告聯盟／服務供應商 · 點選可篩選"), lpMatchWrap(0, 0, 0, dp(10)));

        LinearLayout provBody = new LinearLayout(this);
        provBody.setOrientation(LinearLayout.HORIZONTAL);
        provBody.setGravity(Gravity.CENTER_VERTICAL);
        provCard.addView(provBody, lpMatchWrap(0, 0, 0, 0));

        providerDonut = new DonutChartView(this);
        providerDonut.setOnSliceClickListener(slice -> {
            if (StatsHistoryStore.BUCKET_OTHER.equals(slice.key)) return;
            filterProvider = slice.key.equals(filterProvider) ? null : slice.key;
            refreshUi(true);
        });
        provBody.addView(providerDonut, lpWrap(0, 0, dp(12), 0));

        providerLegend = new LinearLayout(this);
        providerLegend.setOrientation(LinearLayout.VERTICAL);
        provBody.addView(providerLegend, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // Category Donut Card
        LinearLayout catCard = statsCard();
        statsSection.addView(catCard, lpMatchWrap(0, 0, 0, dp(14)));
        catCard.addView(cardTitle("攔截分類分布"), lpMatchWrap(0, 0, 0, 0));
        catCard.addView(cardCaption("廣告／追蹤／分析／系統廣告 · 點選可篩選"), lpMatchWrap(0, 0, 0, dp(10)));

        LinearLayout catBody = new LinearLayout(this);
        catBody.setOrientation(LinearLayout.HORIZONTAL);
        catBody.setGravity(Gravity.CENTER_VERTICAL);
        catCard.addView(catBody, lpMatchWrap(0, 0, 0, 0));

        categoryDonut = new DonutChartView(this);
        categoryDonut.setOnSliceClickListener(slice -> {
            filterCategory = slice.key.equals(filterCategory) ? null : slice.key;
            refreshUi(true);
        });
        catBody.addView(categoryDonut, lpWrap(0, 0, dp(12), 0));

        categoryLegend = new LinearLayout(this);
        categoryLegend.setOrientation(LinearLayout.VERTICAL);
        catBody.addView(categoryLegend, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // Trend Card
        LinearLayout trendCard = statsCard();
        statsSection.addView(trendCard, lpMatchWrap(0, 0, 0, dp(14)));

        trendTitleText = cardTitle("");
        trendCard.addView(trendTitleText, lpMatchWrap(0, 0, 0, dp(8)));

        trendChart = new TrendBarChartView(this);
        trendCard.addView(trendChart, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(132)));

        TextView trendLegend = new TextView(this);
        SpannableString legend = new SpannableString("■ 攔截　■ 放行");
        legend.setSpan(new ForegroundColorSpan(UiPalette.BLOCKED), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        legend.setSpan(new ForegroundColorSpan(UiPalette.ALLOWED), 5, 6, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        trendLegend.setText(legend);
        trendLegend.setTextColor(UiPalette.TEXT_SECONDARY);
        trendLegend.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        trendCard.addView(trendLegend, lpMatchWrap(0, dp(6), 0, 0));

        // Top-10 Rankings Card
        LinearLayout rankCard = statsCard();
        statsSection.addView(rankCard, lpMatchWrap(0, 0, 0, dp(14)));
        rankCard.addView(cardTitle("Top 10 攔截排行"), lpMatchWrap(0, 0, 0, dp(10)));

        LinearLayout rankChips = new LinearLayout(this);
        rankChips.setOrientation(LinearLayout.HORIZONTAL);
        rankCard.addView(rankChips, lpMatchWrap(0, 0, 0, dp(10)));

        rankDomChip = makeRankChip("網域", RankMode.DOMAINS);
        rankProvChip = makeRankChip("供應商", RankMode.PROVIDERS);
        rankRuleChip = makeRankChip("命中規則", RankMode.RULES);
        rankChips.addView(rankDomChip, lpWrap(0, 0, dp(8), 0));
        rankChips.addView(rankProvChip, lpWrap(0, 0, dp(8), 0));
        rankChips.addView(rankRuleChip, lpWrap(0, 0, 0, 0));

        rankContainer = new LinearLayout(this);
        rankContainer.setOrientation(LinearLayout.VERTICAL);
        rankCard.addView(rankContainer, lpMatchWrap(0, 0, 0, 0));

        // Insight card: deadpan, literally true summary of the selected range (AppCopy.insight)
        LinearLayout insightCard = statsCard();
        statsSection.addView(insightCard, lpMatchWrap(0, 0, 0, dp(14)));
        insightCard.addView(reportHeader("綜合分析結論", AppCopy.INSIGHT_CODE), lpMatchWrap(0, 0, 0, 0));
        insightCard.addView(cardCaption("依目前區間彙整 · 本機運算"), lpMatchWrap(0, dp(2), 0, dp(6)));
        insightRows = new LinearLayout(this);
        insightRows.setOrientation(LinearLayout.VERTICAL);
        insightCard.addView(insightRows, lpMatchWrap(0, 0, 0, 0));
        TextView insightFoot = cardCaption(AppCopy.INSIGHT_FOOTER);
        insightFoot.setTextColor(UiPalette.TEXT_MUTED);
        insightFoot.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        insightCard.addView(insightFoot, lpMatchWrap(0, dp(8), 0, 0));

        // Filtered Recent Queries Card (up to 150)
        LinearLayout statsLogCard = statsCard();
        statsSection.addView(statsLogCard, lpMatchWrap(0, 0, 0, 0));

        LinearLayout statsLogHdr = new LinearLayout(this);
        statsLogHdr.setOrientation(LinearLayout.HORIZONTAL);
        statsLogHdr.setGravity(Gravity.CENTER_VERTICAL);
        statsLogCard.addView(statsLogHdr, lpMatchWrap(0, 0, 0, dp(8)));

        TextView slTitle = new TextView(this);
        slTitle.setText("最近查詢（最多 150 筆，點選設定黑白名單）");
        slTitle.setTextColor(UiPalette.TEXT_SECONDARY);
        slTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        statsLogHdr.addView(slTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView statsClearBtn = new TextView(this);
        statsClearBtn.setText("清除紀錄與統計");
        statsClearBtn.setTextColor(UiPalette.BLOCKED);
        statsClearBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        statsClearBtn.setGravity(Gravity.CENTER_VERTICAL);
        statsClearBtn.setMinimumHeight(dp(48));
        statsClearBtn.setPadding(dp(10), 0, 0, 0);
        statsClearBtn.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle("清除紀錄與統計？")
                .setMessage("將清除即時紀錄、所有計數與歷史統計，無法復原。")
                .setPositiveButton("清除", (d, w) -> {
                    VpnStateStore.getInstance().clearLogs();
                    refreshUi(true);
                })
                .setNegativeButton("取消", null)
                .show());
        statsLogHdr.addView(statsClearBtn);

        statsFilterBanner = new TextView(this);
        statsFilterBanner.setTextColor(UiPalette.TEXT_PRIMARY);
        statsFilterBanner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        statsFilterBanner.setPadding(dp(10), 0, dp(10), 0);
        statsFilterBanner.setMinimumHeight(dp(48));
        statsFilterBanner.setGravity(Gravity.CENTER_VERTICAL);
        statsFilterBanner.setBackground(roundRect(UiPalette.BRAND_DIM, UiPalette.BRAND, dp(10), dp(1)));
        statsFilterBanner.setVisibility(View.GONE);
        statsFilterBanner.setOnClickListener(v -> {
            filterProvider = null;
            filterCategory = null;
            refreshUi(true);
        });
        statsLogCard.addView(statsFilterBanner, lpMatchWrap(0, 0, 0, dp(8)));

        statsLogContainer = new LinearLayout(this);
        statsLogContainer.setOrientation(LinearLayout.VERTICAL);
        statsLogCard.addView(statsLogContainer, lpMatchWrap(0, 0, 0, 0));

        statsEmptyLogText = new TextView(this);
        statsEmptyLogText.setText("目前篩選條件下尚無查詢紀錄");
        statsEmptyLogText.setTextColor(UiPalette.TEXT_MUTED);
        statsEmptyLogText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        statsEmptyLogText.setGravity(Gravity.CENTER);
        statsEmptyLogText.setPadding(0, dp(18), 0, dp(18));
        statsLogCard.addView(statsEmptyLogText);
    }

    private TextView makeChip(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tv.setSingleLine(true);
        tv.setPadding(dp(14), 0, dp(14), 0);
        tv.setMinimumHeight(dp(48));
        tv.setGravity(Gravity.CENTER_VERTICAL);
        return tv;
    }

    private TextView makeRangeChip(String text, StatsHistoryStore.Range range) {
        TextView tv = makeChip(text);
        tv.setOnClickListener(v -> {
            statsRange = range;
            refreshUi(true);
        });
        return tv;
    }

    private TextView makeRankChip(String text, RankMode mode) {
        TextView tv = makeChip(text);
        tv.setOnClickListener(v -> {
            rankMode = mode;
            refreshUi(true);
        });
        return tv;
    }

    private TextView makeFilterChip(String text, LogFilter filter) {
        TextView tv = makeChip(text);
        tv.setOnClickListener(v -> {
            currentFilter = filter;
            refreshUi(true);
        });
        return tv;
    }

    /** One SURFACE card with three equal columns (blocked / allowed / ratio) split by hairlines. */
    private TextView[] addStatBar(LinearLayout parent, int bottomMargin) {
        LinearLayout card = makeCard();
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setPadding(dp(8), dp(14), dp(8), dp(14));
        // 攔截成功 = rule block execution rate: did every rule-matched query get its block response (should be 100%)
        String[] labels = {"DNS 攔截", "DNS 放行", "DNS 攔截比例", "攔截成功"};
        int[] colors = {UiPalette.BLOCKED, UiPalette.TEXT_PRIMARY, UiPalette.TEXT_PRIMARY, UiPalette.TEXT_PRIMARY};
        TextView[] vals = new TextView[labels.length];
        for (int i = 0; i < labels.length; i++) {
            if (i > 0) {
                View line = new View(this);
                line.setBackgroundColor(UiPalette.HAIRLINE);
                card.addView(line, new LinearLayout.LayoutParams(dp(1), ViewGroup.LayoutParams.MATCH_PARENT));
            }
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setGravity(Gravity.CENTER_HORIZONTAL);
            col.setPadding(dp(2), 0, dp(2), 0);

            TextView val = new TextView(this);
            val.setText(i == 3 ? VpnStateStore.NO_SAMPLE : "0");
            val.setTextColor(colors[i]);
            val.setTextSize(TypedValue.COMPLEX_UNIT_SP, 34);
            val.setTypeface(UiType.display(this)); // thin display numerals; size, not weight, carries emphasis
            val.setFontFeatureSettings("tnum");
            val.setMaxLines(1);
            val.setGravity(Gravity.CENTER);
            val.setAutoSizeTextTypeUniformWithConfiguration(18, 34, 1, TypedValue.COMPLEX_UNIT_SP);
            // fixed height: autosize with wrap_content never grows back after shrinking;
            // 48dp fits one 34sp Manrope line (1.37em)
            col.addView(val, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));

            TextView lbl = new TextView(this);
            lbl.setText(labels[i]);
            lbl.setTextColor(UiPalette.TEXT_SECONDARY);
            lbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            lbl.setGravity(Gravity.CENTER);
            lbl.setPadding(0, dp(2), 0, 0);
            // one line at any font scale: a label too wide for its column shrinks instead of wrapping
            lbl.setMaxLines(1);
            lbl.setAutoSizeTextTypeUniformWithConfiguration(9, 12, 1, TypedValue.COMPLEX_UNIT_SP);
            int lblH = (int) Math.ceil(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 18f,
                    getResources().getDisplayMetrics())); // 1.5em of 12sp
            col.addView(lbl, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, lblH + dp(2)));

            card.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            vals[i] = val;
        }
        parent.addView(card, lpMatchWrap(0, 0, 0, bottomMargin));
        return vals;
    }

    private void refreshUi() {
        refreshUi(false);
    }

    /** @param force rebuild the live-log rows even during the touch freeze (tab/chip/clear actions). */
    private void refreshUi(boolean force) {
        VpnStateStore store = VpnStateStore.getInstance();
        VpnStateStore.StatsSnapshot snap = store.getSnapshot();
        BlocklistEngine engine = BlocklistEngine.getInstance();
        boolean running = store.isRunning();
        boolean paused = store.isPaused();
        BlocklistEngine.ScopeMode scopeMode = engine.getScopeMode();
        String targetPkg = engine.getTargetPackage();
        String lastErr = store.getLastError();

        // Private DNS check (guarded against OEM restrictions)
        boolean privDnsConflict = false;
        try {
            String privDnsMode = Settings.Global.getString(getContentResolver(), "private_dns_mode");
            privDnsConflict = "hostname".equalsIgnoreCase(privDnsMode);
        } catch (Throwable ignored) {
        }
        privateDnsWarning.setVisibility(privDnsConflict ? View.VISIBLE : View.GONE);

        // Bottom tabs + section visibility (charts render ONLY when the stats tab is visible)
        styleNavTab(tabHomeBtn, activeTab == ActiveTab.HOME);
        styleNavTab(tabStatsBtn, activeTab == ActiveTab.STATS);
        styleNavTab(tabSettingsBtn, activeTab == ActiveTab.SETTINGS);
        homeSection.setVisibility(activeTab == ActiveTab.HOME ? View.VISIBLE : View.GONE);
        // the core already shows the state on HOME; the pill carries it to the other tabs
        statusPill.setVisibility(activeTab == ActiveTab.HOME ? View.GONE : View.VISIBLE);
        statsSection.setVisibility(activeTab == ActiveTab.STATS ? View.VISIBLE : View.GONE);
        settingsSection.setVisibility(activeTab == ActiveTab.SETTINGS ? View.VISIBLE : View.GONE);

        // Status Pill + core visual state
        if (running) startDeadlineMs = 0;
        if (!running) {
            statusPill.setText("● 已關閉");
            statusPill.setTextColor(UiPalette.TEXT_SECONDARY);
            statusPill.setBackground(roundRect(UiPalette.SURFACE_2, UiPalette.HAIRLINE, dp(20), dp(1)));
            boolean hasErr = lastErr != null && !lastErr.isEmpty();
            if (hasErr) startDeadlineMs = 0;
            boolean starting = SystemClock.uptimeMillis() < startDeadlineMs;
            core.setState(hasErr ? Core3dMotion.State.ERROR
                    : starting ? Core3dMotion.State.STARTING : Core3dMotion.State.OFF);

            heroHeadline.setText(starting ? "正在開啟 DNS 防護" : "點擊開啟 DNS 防護");
            if (hasErr) {
                heroSubline.setText("⚠ " + lastErr);
            } else if (scopeMode == BlocklistEngine.ScopeMode.ONLY) {
                heroSubline.setText("目前設定：僅過濾 " + targetPkg);
            } else if (scopeMode == BlocklistEngine.ScopeMode.EXCLUDE) {
                heroSubline.setText("目前設定：全機過濾（排除 " + engine.getExcludedPackagesSnapshot().size() + " 個 App）");
            } else {
                heroSubline.setText("目前設定：全機 DNS 查詢過濾");
            }
            pauseActionBtn.setVisibility(View.INVISIBLE); // keeps its place, so turning on does not move the page
        } else if (paused) {
            long rem = store.getPauseRemainingSeconds();
            statusPill.setText("● 暫停放行");
            statusPill.setTextColor(UiPalette.PAUSED);
            statusPill.setBackground(roundRect(UiPalette.PAUSED_BG, UiPalette.PAUSED, dp(20), dp(1)));
            core.setState(Core3dMotion.State.PAUSED);

            heroHeadline.setText("已暫停過濾（剩餘 " + rem + " 秒）");
            heroSubline.setText("DNS 查詢暫時放行，時間到後自動恢復");
            pauseActionBtn.setVisibility(View.VISIBLE);
            pauseActionBtn.setText("立即恢復過濾");
            pauseActionBtn.setTextColor(UiPalette.PROTECTED);
            pauseActionBtn.setBackground(roundRect(UiPalette.PROTECTED_BG, UiPalette.PROTECTED, dp(24), dp(1)));
        } else {
            statusPill.setText("● 保護中");
            statusPill.setTextColor(UiPalette.PROTECTED);
            statusPill.setBackground(roundRect(UiPalette.PROTECTED_BG, UiPalette.PROTECTED, dp(20), dp(1)));
            core.setState(Core3dMotion.State.ACTIVE);

            if (scopeMode == BlocklistEngine.ScopeMode.ONLY) {
                heroHeadline.setText("單一 App DNS 過濾中");
                heroSubline.setText("目標套件：" + targetPkg + " · 其他 App 直連");
            } else if (scopeMode == BlocklistEngine.ScopeMode.EXCLUDE) {
                heroHeadline.setText("全機 DNS 過濾中（含排除名單）");
                heroSubline.setText("已排除 " + engine.getExcludedPackagesSnapshot().size() + " 個 App · 主流量直連不耗電");
            } else {
                heroHeadline.setText("全機 DNS 過濾中");
                heroSubline.setText("僅過濾 DNS 查詢 · 主流量直連不耗電");
            }
            pauseActionBtn.setVisibility(View.VISIBLE);
            pauseActionBtn.setText("暫停 60 秒（臨時放行 DNS）");
            pauseActionBtn.setTextColor(UiPalette.TEXT_PRIMARY);
            pauseActionBtn.setBackground(glass(dp(24), dp(1)));
        }

        // Stats (atomic snapshot, 1.5s burst-deduplicated events; failed & paused excluded from ratio denominator)
        statBlockedValue.setText(String.valueOf(snap.blocked));
        statAllowedValue.setText(String.valueOf(snap.allowed));
        statRatioValue.setText(VpnStateStore.formatBlockRate(snap.blocked, snap.allowed));
        statRuleValue.setText(VpnStateStore.formatRuleExecutionRate(snap.ruleBlockWrites, snap.ruleBlockAttempts));
        statMetaFull = "失敗 " + snap.failed
                + " · 暫停放行 " + snap.paused
                + " · 原始封包 " + snap.getRawTotal()
                + "（以 1.5 秒去重事件計，非廣告展示攔截率）\n"
                + ruleExecutionLine(snap.ruleBlockWrites, snap.ruleBlockAttempts);

        // Settings subtitles
        if (scopeMode == BlocklistEngine.ScopeMode.ONLY) {
            modeSubtitle.setText("僅過濾 " + targetPkg + "（變更範圍會自動重建 VPN）");
        } else if (scopeMode == BlocklistEngine.ScopeMode.EXCLUDE) {
            modeSubtitle.setText("全機排除 " + engine.getExcludedPackagesSnapshot().size() + " 個 App（點此編輯）");
        } else {
            modeSubtitle.setText("目前為全機 DNS 過濾（點此切換多 App 排除或單 App）");
        }

        BlocklistEngine.RuleSnapshot snapRules = engine.getActiveSnapshot();
        String srcLabel = BlocklistEngine.SOURCE_MANUAL_UPDATE.equals(snapRules.source) ? "手動更新" : "內建";
        String ruleNotice = RuleUpdateManager.getStoreNotice();
        rulesCountSubtitle.setText(srcLabel + " " + snapRules.version + "（" + snapRules.size() + " 條）· 自訂黑 "
                + engine.getUserBlacklistCount() + " · 白 " + engine.getUserWhitelistCount()
                + (ruleNotice.isEmpty() ? "" : "\n" + ruleNotice)
                + (engine.getUserListsNotice().isEmpty() ? "" : "\n" + engine.getUserListsNotice()));

        String dohTag = engine.isBlockKnownDoh() ? " · 已擋 DoH 繞道" : "";
        privacySubtitle.setText(engine.getUpstreamMode().displayLabel + dohTag);

        suppressSwitchCallback = true;
        loggingToggleSwitch.setChecked(store.isLoggingEnabled());
        suppressSwitchCallback = false;

        // Filter Chips
        styleChip(chipAll, currentFilter == LogFilter.ALL);
        styleChip(chipBlocked, currentFilter == LogFilter.BLOCKED);
        styleChip(chipAllowed, currentFilter == LogFilter.ALLOWED);

        // Recent logs (only update the active tab; defer row rebuilds while the user is touching)
        boolean defer = !force
                && LogRenderGate.shouldDefer(logTouchActive, SystemClock.uptimeMillis(), logFreezeUntilMs);
        logRefreshPending = defer;
        if (activeTab != ActiveTab.HOME) logContainer.removeAllViews();
        if (activeTab != ActiveTab.STATS) statsLogContainer.removeAllViews();
        if (!started) return; // onStart renders them
        if (activeTab == ActiveTab.HOME) {
            if (!defer) renderLogs(logContainer, emptyLogText, snap.recentQueries, 50, false);
        } else if (activeTab == ActiveTab.STATS) {
            refreshStatsTab(store, snap, defer);
        }
    }

    private void styleNavTab(TextView tv, boolean selected) {
        tv.setSelected(selected);
        int color = selected ? UiPalette.BRAND : UiPalette.TEXT_SECONDARY;
        tv.setTextColor(color);
        tv.setTypeface(selected ? UiType.SEMIBOLD : UiType.REGULAR);
        LayerDrawable icon = (LayerDrawable) tv.getCompoundDrawables()[1];
        icon.getDrawable(0).setAlpha(selected ? 255 : 0);
        icon.getDrawable(1).setTint(color);
    }

    private void refreshStatsTab(VpnStateStore store, VpnStateStore.StatsSnapshot liveSnap, boolean deferLogs) {
        styleChip(rangeTodayChip, statsRange == StatsHistoryStore.Range.TODAY);
        styleChip(range7dChip, statsRange == StatsHistoryStore.Range.LAST_7_DAYS);
        styleChip(range30dChip, statsRange == StatsHistoryStore.Range.LAST_30_DAYS);
        styleChip(rangeAllChip, statsRange == StatsHistoryStore.Range.ALL_TIME);

        StatsHistoryStore.WindowSummary summary = store.getWindowSummary(statsRange);
        statsBlockedVal.setText(String.valueOf(summary.blocked));
        statsAllowedVal.setText(String.valueOf(summary.allowed));
        statsRatioVal.setText(VpnStateStore.formatBlockRate(summary.blocked, summary.allowed));
        statsRuleVal.setText(VpnStateStore.formatRuleExecutionRate(summary.ruleBlockWrites, summary.ruleBlockAttempts));
        statsMetaFull = "失敗 " + summary.failed
                + " · 暫停放行 " + summary.paused
                + " · 快取命中 " + summary.cacheHits
                + " · 原始封包 " + summary.rawTotal
                + "\n" + ruleExecutionLine(summary.ruleBlockWrites, summary.ruleBlockAttempts)
                + "\n保留上限 30 日；來源依規則歸類，非發起 App 歸因，非廣告展示攔截率";

        // Provider Donut + Legend
        List<StatsChartMath.Slice> provSlices = StatsChartMath.buildSlices(summary.byProvider, 6, false);
        providerDonut.setData("供應商分布", summary.blocked, provSlices, filterProvider);
        renderLegend(providerLegend, provSlices, filterProvider, slice -> {
            if (StatsHistoryStore.BUCKET_OTHER.equals(slice.key)) return;
            filterProvider = slice.key.equals(filterProvider) ? null : slice.key;
            refreshUi(true);
        });

        // Category Donut + Legend
        List<StatsChartMath.Slice> catSlices = StatsChartMath.buildSlices(summary.byCategory, 6, true);
        categoryDonut.setData("分類分布", summary.blocked, catSlices, filterCategory);
        renderLegend(categoryLegend, catSlices, filterCategory, slice -> {
            filterCategory = slice.key.equals(filterCategory) ? null : slice.key;
            refreshUi(true);
        });

        // Trend chart
        if (statsRange == StatsHistoryStore.Range.TODAY) {
            trendTitleText.setText("今日每小時 DNS 趨勢（0–23 時）");
            String[] hrs = new String[24];
            for (int h = 0; h < 24; h++) hrs[h] = h + "h";
            trendChart.setSeries("今日每小時趨勢", summary.hourlyBlocked, summary.hourlyAllowed, hrs);
        } else {
            int n = summary.dailyTrend.size();
            trendTitleText.setText(statsRange == StatsHistoryStore.Range.LAST_7_DAYS
                    ? "近 7 日 DNS 趨勢"
                    : "近 30 日 DNS 趨勢");
            long[] bArr = new long[n];
            long[] aArr = new long[n];
            String[] dLabels = new String[n];
            for (int i = 0; i < n; i++) {
                StatsHistoryStore.DayTrendPoint pt = summary.dailyTrend.get(i);
                bArr[i] = pt.blocked;
                aArr[i] = pt.allowed;
                dLabels[i] = pt.dayKey.length() >= 10 ? pt.dayKey.substring(5) : pt.dayKey;
            }
            trendChart.setSeries(trendTitleText.getText().toString(), bArr, aArr, dLabels);
        }

        // Top-10 rankings
        styleChip(rankDomChip, rankMode == RankMode.DOMAINS);
        styleChip(rankProvChip, rankMode == RankMode.PROVIDERS);
        styleChip(rankRuleChip, rankMode == RankMode.RULES);
        List<StatsHistoryStore.RankItem> items = (rankMode == RankMode.DOMAINS)
                ? summary.topDomains
                : (rankMode == RankMode.PROVIDERS ? summary.topProviders : summary.topRules);
        boolean isApprox = (rankMode == RankMode.DOMAINS)
                ? summary.topDomainsApprox
                : (rankMode == RankMode.PROVIDERS ? summary.topProvidersApprox : summary.topRulesApprox);
        renderRankList(items, isApprox);

        StatsHistoryStore.RankItem topProvider = summary.topProviders.isEmpty() ? null : summary.topProviders.get(0);
        List<String[]> insight = AppCopy.insight(periodLabel(), summary.blocked, summary.allowed,
                VpnStateStore.formatBlockRate(summary.blocked, summary.allowed),
                topProvider == null ? null : topProvider.key, topProvider == null ? 0 : topProvider.count,
                statsRange == StatsHistoryStore.Range.TODAY ? summary.hourlyBlocked : null,
                summary.ruleBlockWrites, summary.ruleBlockAttempts, summary.failed);
        insightRows.removeAllViews();
        for (int i = 0; i < insight.size(); i++) {
            addReportRow(insightRows, insight.get(i)[0], insight.get(i)[1], i == 0, dp(96));
        }

        // Active filter banner + up to 150 recent queries
        if (filterProvider != null || filterCategory != null) {
            StringBuilder fb = new StringBuilder("目前篩選：");
            if (filterProvider != null) fb.append("供應商=").append(filterProvider).append(" ");
            if (filterCategory != null) fb.append("分類=").append(StatsChartMath.categoryDisplayLabel(filterCategory));
            fb.append("  ✕ 清除篩選");
            statsFilterBanner.setText(fb.toString());
            statsFilterBanner.setVisibility(View.VISIBLE);
        } else {
            statsFilterBanner.setVisibility(View.GONE);
        }
        if (!deferLogs) renderLogs(statsLogContainer, statsEmptyLogText, liveSnap.recentQueries, VpnStateStore.MAX_LOG_ENTRIES, true);
    }

    private void renderLegend(
            LinearLayout container,
            List<StatsChartMath.Slice> slices,
            String selectedKey,
            DonutChartView.OnSliceClickListener onClick) {
        container.removeAllViews();
        if (slices.isEmpty()) {
            TextView tv = new TextView(this);
            tv.setText("開啟防護並產生攔截後顯示");
            tv.setTextColor(UiPalette.TEXT_MUTED);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            container.addView(tv);
            return;
        }
        for (StatsChartMath.Slice s : slices) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(4), dp(4), dp(4), dp(4));
            row.setMinimumHeight(dp(48));
            boolean sel = selectedKey != null && selectedKey.equals(s.key);
            if (sel) {
                row.setBackground(roundRect(UiPalette.BRAND_DIM, UiPalette.BRAND, dp(8), dp(1)));
            }
            row.setOnClickListener(v -> onClick.onSliceClicked(s));

            View dot = new View(this);
            dot.setBackground(circle(s.color, 0, 0));
            row.addView(dot, new LinearLayout.LayoutParams(dp(10), dp(10)));

            // Name above the value: the column beside the donut is too narrow for both on one line.
            LinearLayout text = new LinearLayout(this);
            text.setOrientation(LinearLayout.VERTICAL);
            text.setPadding(dp(8), 0, 0, 0);
            row.addView(text, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView name = new TextView(this);
            name.setText(s.label);
            name.setTextColor(sel ? UiPalette.TEXT_PRIMARY : UiPalette.TEXT_SECONDARY);
            name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            name.setMaxLines(2);
            name.setEllipsize(TextUtils.TruncateAt.END);
            text.addView(name);

            TextView val = new TextView(this);
            val.setText(s.count + " (" + StatsChartMath.formatPercent(s.percent) + ")");
            val.setTextColor(UiPalette.TEXT_PRIMARY);
            val.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            val.setTypeface(UiType.MEDIUM);
            val.setFontFeatureSettings("tnum");
            text.addView(val);

            container.addView(row, lpMatchWrap(0, 0, 0, dp(2)));
        }
    }

    private void renderRankList(List<StatsHistoryStore.RankItem> items, boolean isApprox) {
        rankContainer.removeAllViews();
        if (items == null || items.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("目前區間尚無攔截排行資料");
            empty.setTextColor(UiPalette.TEXT_MUTED);
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            empty.setPadding(0, dp(10), 0, dp(10));
            rankContainer.addView(empty);
            return;
        }
        if (isApprox) {
            TextView approxNote = new TextView(this);
            approxNote.setText("* 部分低頻項目已依上限折疊為 Other，排行僅反映具名追蹤項目（近似）");
            approxNote.setTextColor(UiPalette.PAUSED);
            approxNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            approxNote.setPadding(dp(2), 0, dp(2), dp(6));
            rankContainer.addView(approxNote);
        }
        int idx = 1;
        for (StatsHistoryStore.RankItem item : items) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(2), dp(7), dp(2), dp(7));

            TextView num = new TextView(this);
            num.setText(idx + ".");
            num.setTextColor(idx <= 3 ? UiPalette.BLOCKED : UiPalette.TEXT_MUTED);
            num.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            num.setTypeface(UiType.MEDIUM);
            num.setFontFeatureSettings("tnum");
            num.setMinWidth(dp(24));
            row.addView(num);

            TextView keyTv = new TextView(this);
            keyTv.setText(item.key);
            keyTv.setTextColor(UiPalette.TEXT_PRIMARY);
            keyTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            keyTv.setTypeface(UiType.REGULAR);
            keyTv.setSingleLine(true);
            keyTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            row.addView(keyTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView cnt = new TextView(this);
            cnt.setText(String.valueOf(item.count));
            cnt.setTextColor(UiPalette.BLOCKED);
            cnt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            cnt.setTypeface(UiType.MEDIUM);
            cnt.setFontFeatureSettings("tnum");
            cnt.setPadding(dp(8), 0, 0, 0);
            row.addView(cnt);

            rankContainer.addView(row, lpMatchWrap(0, 0, 0, 0));
            View sep = new View(this);
            sep.setBackgroundColor(UiPalette.HAIRLINE);
            rankContainer.addView(sep, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
            idx++;
        }
    }

    private void styleChip(TextView tv, boolean selected) {
        tv.setSelected(selected);
        if (selected) {
            // white on the violet tint: BRAND-on-BRAND_DIM drops below 4.5:1 once cards are glass
            tv.setTextColor(UiPalette.TEXT_PRIMARY);
            tv.setBackground(roundRect(UiPalette.BRAND_DIM, UiPalette.BRAND, dp(24), dp(1)));
        } else {
            tv.setTextColor(UiPalette.TEXT_SECONDARY);
            tv.setBackground(glass(dp(24), dp(1)));
        }
    }

    private void renderLogs(
            LinearLayout container,
            TextView emptyView,
            List<VpnStateStore.QueryEntry> entries,
            int maxRows,
            boolean applyStatsFilters) {
        container.removeAllViews();
        int shown = 0;
        for (VpnStateStore.QueryEntry e : entries) {
            if (!applyStatsFilters) {
                if (currentFilter == LogFilter.BLOCKED && e.outcome != VpnStateStore.Outcome.BLOCKED) continue;
                if (currentFilter == LogFilter.ALLOWED && e.outcome != VpnStateStore.Outcome.ALLOWED) continue;
            } else {
                if (filterProvider != null && !filterProvider.equals(e.provider)) continue;
                if (filterCategory != null && !filterCategory.equals(e.category)) continue;
            }
            if (shown >= maxRows) break;

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(4), dp(9), dp(4), dp(9));
            row.setMinimumHeight(dp(48));
            row.setOnClickListener(v -> showDomainActionDialog(e.domain, e.isBlocked()));

            TextView badge = new TextView(this);
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            badge.setPadding(dp(7), dp(3), dp(7), dp(3));
            switch (e.outcome) {
                case BLOCKED:
                    badge.setText("攔截");
                    badge.setTextColor(UiPalette.BLOCKED);
                    badge.setBackground(roundRect(UiPalette.BLOCKED_BG, 0x00000000, dp(6), 0));
                    break;
                case ALLOWED:
                    badge.setText("放行");
                    badge.setTextColor(UiPalette.TEXT_SECONDARY);
                    badge.setBackground(roundRect(UiPalette.SURFACE_2, 0x00000000, dp(6), 0));
                    break;
                case PAUSED:
                    badge.setText("暫停");
                    badge.setTextColor(UiPalette.PAUSED);
                    badge.setBackground(roundRect(UiPalette.PAUSED_BG, 0x00000000, dp(6), 0));
                    break;
                case FAILED:
                default:
                    badge.setText("失敗");
                    badge.setTextColor(UiPalette.TEXT_SECONDARY);
                    badge.setBackground(roundRect(UiPalette.SURFACE_2, 0x00000000, dp(6), 0));
                    break;
            }
            row.addView(badge, lpWrap(0, 0, dp(10), 0));

            LinearLayout textCol = new LinearLayout(this);
            textCol.setOrientation(LinearLayout.VERTICAL);

            TextView dom = new TextView(this);
            dom.setText(e.domain);
            dom.setTextColor(e.isBlocked() ? UiPalette.TEXT_PRIMARY : UiPalette.TEXT_SECONDARY);
            dom.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            dom.setTypeface(UiType.REGULAR);
            dom.setSingleLine(true);
            dom.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            textCol.addView(dom);

            if (e.isBlocked() && e.provider != null && !e.provider.isEmpty()) {
                TextView meta = new TextView(this);
                meta.setText(e.provider + " · " + StatsChartMath.categoryDisplayLabel(e.category));
                meta.setTextColor(UiPalette.TEXT_MUTED);
                meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                meta.setSingleLine(true);
                meta.setEllipsize(TextUtils.TruncateAt.END);
                textCol.addView(meta);
            }
            row.addView(textCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView ts = new TextView(this);
            ts.setText(timeFmt.format(new Date(e.timestampMs)));
            ts.setTextColor(UiPalette.TEXT_MUTED);
            ts.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            ts.setFontFeatureSettings("tnum");
            ts.setPadding(dp(8), 0, 0, 0);
            row.addView(ts);

            container.addView(row, lpMatchWrap(0, 0, 0, 0));

            View sep = new View(this);
            sep.setBackgroundColor(UiPalette.HAIRLINE);
            container.addView(sep, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
            shown++;
        }
        emptyView.setVisibility(shown == 0 ? View.VISIBLE : View.GONE);
    }

    private void showDomainActionDialog(String domain, boolean currentlyBlocked) {
        BlocklistEngine engine = BlocklistEngine.getInstance();
        String[] actions = currentlyBlocked
                ? new String[]{"加入白名單（永久放行此網域）", "取消"}
                : new String[]{"加入黑名單（永久攔截此網域）", "取消"};
        new AlertDialog.Builder(this)
                .setTitle(domain)
                .setItems(actions, (d, which) -> {
                    if (which == 0) {
                        if (currentlyBlocked) {
                            if (addUserRule(domain, false)) {
                                Toast.makeText(this, "已加入白名單：" + domain + "\n" + AppCopy.TOAST_WHITELIST, Toast.LENGTH_LONG).show();
                            }
                        } else if (addUserRule(domain, true)) {
                            Toast.makeText(this, "已加入黑名單：" + domain, Toast.LENGTH_SHORT).show();
                        }
                    }
                })
                .show();
    }

    /** Adds the domain and refreshes, or says why it was refused. */
    private boolean addUserRule(String domain, boolean block) {
        BlocklistEngine.AddResult result = BlocklistEngine.getInstance().addUserRule(this, domain, block);
        if (result == BlocklistEngine.AddResult.ADDED) {
            refreshUi();
            return true;
        }
        Toast.makeText(this, result == BlocklistEngine.AddResult.FULL
                ? "自訂名單已達 " + UserLists.MAX_DOMAINS + " 個網域上限，請先移除不需要的項目"
                : "請輸入有效的網域名稱", Toast.LENGTH_LONG).show();
        return false;
    }

    private void showScopeDialog() {
        BlocklistEngine engine = BlocklistEngine.getInstance();
        String[] options = new String[]{
                "全機 DNS 過濾（預設）",
                "全機排除多個 App（" + engine.getExcludedPackagesSnapshot().size() + " 個）",
                "僅過濾單一 App（" + (engine.getTargetPackage().isEmpty() ? "未指定" : engine.getTargetPackage()) + "）"
        };
        new AlertDialog.Builder(this)
                .setTitle("選擇防護範圍（變更會重建 VPN）")
                .setItems(options, (d, which) -> {
                    if (which == 0) {
                        engine.setSingleAppTarget(this, false, engine.getTargetPackage());
                        AdShieldVpnService.reconfigureIfRunning(this);
                        refreshUi();
                    } else if (which == 1) {
                        promptExcludedPackages();
                    } else if (which == 2) {
                        promptTargetPackage();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void promptExcludedPackages() {
        BlocklistEngine engine = BlocklistEngine.getInstance();
        List<String> sorted = new ArrayList<>(engine.getExcludedPackagesSnapshot());
        Collections.sort(sorted);
        StringBuilder init = new StringBuilder();
        for (int i = 0; i < sorted.size(); i++) {
            if (i > 0) init.append('\n');
            init.append(sorted.get(i));
        }
        EditText input = new EditText(this);
        input.setHint("每行一個套件名，例如 com.bank.app");
        input.setText(init.toString());
        input.setTextColor(UiPalette.TEXT_PRIMARY);
        input.setHintTextColor(UiPalette.TEXT_MUTED);
        input.setSingleLine(false);
        input.setMinLines(3);
        input.setPadding(dp(20), dp(14), dp(20), dp(14));

        new AlertDialog.Builder(this)
                .setTitle("多 App 排除名單（全機過濾但略過這些 App）")
                .setMessage("遵守 Android VpnService 規範：排除模式與「僅單一 App」互斥，套用後會重建 VPN。")
                .setView(input)
                .setPositiveButton("套用", (d, w) -> {
                    java.util.Set<String> set = new java.util.HashSet<>();
                    for (String line : input.getText().toString().split("[\\r\\n,]+")) {
                        String p = line.trim();
                        if (!p.isEmpty() && p.contains(".")) set.add(p);
                    }
                    engine.setExcludePackages(this, set);
                    AdShieldVpnService.reconfigureIfRunning(this);
                    refreshUi();
                })
                .setNeutralButton("清空回全機", (d, w) -> {
                    engine.setExcludePackages(this, Collections.emptySet());
                    AdShieldVpnService.reconfigureIfRunning(this);
                    refreshUi();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showPrivacyUpstreamDialog() {
        BlocklistEngine engine = BlocklistEngine.getInstance();
        String[] opts = new String[]{
                "上游 DNS 模式：" + engine.getUpstreamMode().displayLabel,
                "規則分類開關（廣告／追蹤／分析／系統廣告）",
                "阻擋常見 DoH 繞道網域：" + (engine.isBlockKnownDoh() ? "已開啟" : "已關閉"),
                "匯出自訂黑白名單",
                "匯入自訂黑白名單",
                "匯出本機統計彙總摘要到剪貼簿（不含查詢明細）",
                "使用聲明（防護邊界、隱私與限制）"
        };
        new AlertDialog.Builder(this)
                .setTitle("加密上游 DNS 與隱私設定")
                .setItems(opts, (d, which) -> {
                    switch (which) {
                        case 0: showUpstreamModePicker(); break;
                        case 1: showCategoryTogglesDialog(); break;
                        case 2:
                            engine.setBlockKnownDoh(this, !engine.isBlockKnownDoh());
                            Toast.makeText(this, engine.isBlockKnownDoh()
                                    ? "已開啟常見 DoH 繞道阻擋" : "已關閉 DoH 繞道阻擋", Toast.LENGTH_SHORT).show();
                            refreshUi();
                            break;
                        case 3: exportUserLists(); break;
                        case 4: promptImportUserLists(); break;
                        case 5: exportStatsSummaryToClipboard(); break;
                        case 6: showNoticeDialog(); break;
                    }
                })
                .setNegativeButton("關閉", null)
                .show();
    }

    private void showUpstreamModePicker() {
        BlocklistEngine engine = BlocklistEngine.getInstance();
        UpstreamDnsResolver.Mode[] modes = UpstreamDnsResolver.Mode.values();
        String[] labels = new String[modes.length];
        int checked = 0;
        for (int i = 0; i < modes.length; i++) {
            labels[i] = modes[i].displayLabel;
            if (modes[i] == engine.getUpstreamMode()) checked = i;
        }
        new AlertDialog.Builder(this)
                .setTitle("選擇上游 DNS（加密模式絕不默默回退明文）")
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    d.dismiss();
                    UpstreamDnsResolver.Mode chosen = modes[which];
                    if (chosen == UpstreamDnsResolver.Mode.CUSTOM_DOT) {
                        promptCustomDot();
                    } else {
                        engine.setUpstreamConfig(this, chosen, engine.getCustomDotSpec());
                        refreshUi();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void promptCustomDot() {
        BlocklistEngine engine = BlocklistEngine.getInstance();
        EditText input = new EditText(this);
        input.setHint("格式：IP:Port#Hostname，例如 9.9.9.9:853#dns.quad9.net");
        input.setText(engine.getCustomDotSpec());
        input.setTextColor(UiPalette.TEXT_PRIMARY);
        input.setHintTextColor(UiPalette.TEXT_MUTED);
        input.setPadding(dp(20), dp(14), dp(20), dp(14));

        new AlertDialog.Builder(this)
                .setTitle("自訂 DoT 伺服器（嚴格 TLS 驗證）")
                .setMessage("需填寫 IPv4 位址避免 VPN 啟動迴圈；憑證或主機名驗證失敗時直接回報失敗，不會退回明文。")
                .setView(input)
                .setPositiveButton("套用", (d, w) -> {
                    String spec = input.getText().toString().trim();
                    if (UpstreamDnsResolver.parseCustomDotSpec(spec) == null) {
                        Toast.makeText(this, "格式無效，範例：9.9.9.9:853#dns.quad9.net", Toast.LENGTH_LONG).show();
                        return;
                    }
                    engine.setUpstreamConfig(this, UpstreamDnsResolver.Mode.CUSTOM_DOT, spec);
                    refreshUi();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showCategoryTogglesDialog() {
        BlocklistEngine engine = BlocklistEngine.getInstance();
        String[] cats = new String[]{
                BlocklistEngine.CAT_AD,
                BlocklistEngine.CAT_TRACKER,
                BlocklistEngine.CAT_ANALYTICS,
                BlocklistEngine.CAT_SYSTEM_AD
        };
        String[] labels = new String[]{"廣告 (ad)", "追蹤 (tracker)", "分析 (analytics)", "系統廣告 (system_ad)"};
        boolean[] states = new boolean[cats.length];
        for (int i = 0; i < cats.length; i++) states[i] = engine.isCategoryEnabled(cats[i]);

        new AlertDialog.Builder(this)
                .setTitle("規則分類開關")
                .setMultiChoiceItems(labels, states, (d, which, isChecked) ->
                        engine.setCategoryEnabled(this, cats[which], isChecked))
                .setPositiveButton("完成", (d, w) -> refreshUi())
                .show();
    }

    private void exportUserLists() {
        String text = BlocklistEngine.getInstance().exportUserListsText();
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("匯出自訂黑白名單")
                .setMessage(text.length() > MAX_CLIP_CHARS ? "名單太長，不適合剪貼簿，請存成檔案。" : "存成檔案，或複製到剪貼簿。")
                .setPositiveButton("存成檔案", (d, w) -> pickFile(new Intent(Intent.ACTION_CREATE_DOCUMENT)
                        .putExtra(Intent.EXTRA_TITLE, "adshield-rules.txt"), REQ_EXPORT))
                .setNegativeButton("取消", null);
        if (text.length() <= MAX_CLIP_CHARS) {
            b.setNeutralButton("複製到剪貼簿", (d, w) -> {
                copyToClipboard("AdShield Custom Rules", text);
                Toast.makeText(this, "已複製自訂黑白名單到剪貼簿", Toast.LENGTH_SHORT).show();
            });
        }
        b.show();
    }

    private void pickFile(Intent intent, int request) {
        try {
            startActivityForResult(intent.addCategory(Intent.CATEGORY_OPENABLE)
                    .setType(request == REQ_EXPORT ? "text/plain" : "*/*"), request);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "找不到系統檔案選擇器", Toast.LENGTH_LONG).show();
        }
    }

    private void writeUserLists(Uri uri) {
        new Thread(() -> {
            String msg = "已匯出自訂黑白名單";
            try (OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
                if (out == null) throw new IOException("無法開啟檔案");
                out.write(BlocklistEngine.getInstance().exportUserListsText().getBytes(StandardCharsets.UTF_8));
            } catch (Exception e) {
                msg = "匯出失敗，檔案可能不完整：" + e.getMessage();
            }
            showRuleStoreResult(msg);
        }, "AdShield-ListExport").start();
    }

    private void promptImportUserLists() {
        EditText input = new EditText(this);
        input.setHint("每行格式：ALLOW example.com 或 BLOCK ads.example.com");
        input.setTextColor(UiPalette.TEXT_PRIMARY);
        input.setHintTextColor(UiPalette.TEXT_MUTED);
        input.setSingleLine(false);
        input.setMinLines(4);
        input.setMaxLines(10);
        input.setPadding(dp(20), dp(14), dp(20), dp(14));
        // Refuses the whole paste: cutting it short would silently import part of a list
        input.setFilters(new InputFilter[]{(source, start, end, dest, dstart, dend) -> {
            if (dest.length() - (dend - dstart) + (end - start) <= MAX_CLIP_CHARS) return null;
            Toast.makeText(this, "內容太長，沒有貼上。請改用「選擇檔案」", Toast.LENGTH_LONG).show();
            return dest.subSequence(dstart, dend);
        }});

        new AlertDialog.Builder(this)
                .setTitle("匯入自訂黑白名單")
                .setView(input)
                .setPositiveButton("檢查內容", (d, w) -> {
                    String text = input.getText().toString();
                    planUserListImport(() -> text);
                })
                .setNeutralButton("選擇檔案", (d, w) -> pickFile(new Intent(Intent.ACTION_OPEN_DOCUMENT), REQ_IMPORT))
                .setNegativeButton("取消", null)
                .show();
    }

    /** Reads and checks an import in the background, then asks. Nothing has changed when it is cancelled. */
    private void planUserListImport(Callable<String> source) {
        AtomicBoolean cancelled = new AtomicBoolean();
        AlertDialog loading = new AlertDialog.Builder(this)
                .setTitle("匯入自訂黑白名單")
                .setMessage("正在檢查內容…")
                .setNegativeButton("取消", (d, w) -> cancelled.set(true))
                .setOnCancelListener(d -> cancelled.set(true))
                .show();
        new Thread(() -> {
            UserLists.Plan plan = null;
            String error = null;
            try {
                plan = BlocklistEngine.getInstance().planImport(source.call());
            } catch (Exception e) {
                error = "無法匯入（維持原名單）：" + e.getMessage();
            }
            UserLists.Plan result = plan;
            String msg = error;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || cancelled.get()) return;
                loading.dismiss();
                if (result == null) Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                else confirmUserListImport(result);
            });
        }, "AdShield-ListCheck").start();
    }

    private void confirmUserListImport(UserLists.Plan plan) {
        StringBuilder m = new StringBuilder("新增 " + plan.added + " · 改方向 " + plan.switched
                + " · 已存在 " + plan.unchanged + " · 重複行 " + plan.repeated + " · 無效行 " + plan.invalid);
        if (!plan.conflicts.isEmpty()) {
            m.append("\n\n同時寫了 ALLOW 與 BLOCK 的網域 ").append(plan.conflicts.size()).append(" 個，以最後一行為準：");
            int shown = 0;
            for (String domain : plan.conflicts) {
                if (++shown > 3) break;
                m.append("\n").append(domain).append(" → ")
                        .append(plan.replacement.blocked.contains(domain) ? "BLOCK" : "ALLOW");
            }
        }
        if (plan.invalid > 0) m.append("\n\n無效行會略過：\n").append(TextUtils.join("\n", plan.invalidSamples));
        boolean canMerge = plan.mergeChanges() && plan.base.mayBecome(plan.merged);
        boolean canReplace = plan.replacement.size() > 0 && plan.dropped() > 0 && plan.base.mayBecome(plan.replacement);
        if (canMerge) m.append("\n\n合併後共 ").append(plan.merged.size()).append(" 條。");
        else if (plan.mergeChanges()) {
            m.append("\n\n合併後會有 ").append(plan.merged.size()).append(" 條，超過 ")
                    .append(UserLists.MAX_DOMAINS).append(" 個網域上限，不能合併。");
        } else m.append("\n\n沒有可合併的變更。");
        if (canReplace) {
            m.append("\n取代：只保留這份內容的 ").append(plan.replacement.size()).append(" 條，移除現有 ")
                    .append(plan.dropped()).append(" 條。");
        }
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("確認匯入")
                .setMessage(m)
                .setNegativeButton("取消", null);
        if (canMerge) b.setPositiveButton("合併", (d, w) -> applyUserListImport(plan, false));
        if (canReplace) b.setNeutralButton("取代全部", (d, w) -> applyUserListImport(plan, true));
        b.show();
    }

    private void applyUserListImport(UserLists.Plan plan, boolean replace) {
        new Thread(() -> {
            String msg;
            try {
                BlocklistEngine.getInstance().applyImport(this, plan, replace);
                msg = "已匯入，自訂名單共 " + (replace ? plan.replacement : plan.merged).size() + " 條";
            } catch (Exception e) {
                msg = "匯入失敗（維持原名單）：" + e.getMessage();
            }
            showRuleStoreResult(msg);
        }, "AdShield-ListImport").start();
    }

    private void exportStatsSummaryToClipboard() {
        StatsHistoryStore.WindowSummary s = VpnStateStore.getInstance().getWindowSummary(StatsHistoryStore.Range.LAST_30_DAYS);
        String summary = "AdShield 30日統計摘要（不含完整查詢紀錄）\n"
                + "DNS 攔截: " + s.blocked + "\n"
                + "DNS 放行: " + s.allowed + "\n"
                + "DNS 攔截比例: " + VpnStateStore.formatBlockRate(s.blocked, s.allowed) + "\n"
                + "失敗: " + s.failed + " | 暫停放行: " + s.paused + " | 快取命中: " + s.cacheHits + "\n"
                + ruleExecutionLine(s.ruleBlockWrites, s.ruleBlockAttempts) + "\n";
        copyToClipboard("AdShield Stats Summary", summary);
        Toast.makeText(this, "已複製 30 日統計彙總摘要到剪貼簿", Toast.LENGTH_SHORT).show();
    }

    /** Raw-query count of local block responses written to the TUN; not an ad blocking rate. */
    private static String ruleExecutionLine(long writes, long attempts) {
        return "攔截成功（規則執行成功率） " + VpnStateStore.formatRuleExecutionRate(writes, attempts)
                + "（寫入 " + writes + "／應攔截 " + attempts + "，失敗 " + (attempts - writes)
                + "；原始查詢，自 W5.7 起收集，僅代表本機回應寫入）";
    }

    private void copyToClipboard(String label, String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            ClipData clip = ClipData.newPlainText(label, text);
            if (Build.VERSION.SDK_INT >= 33) {
                PersistableBundle extras = new PersistableBundle();
                extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
                clip.getDescription().setExtras(extras);
            }
            cm.setPrimaryClip(clip);
        }
    }

    /** The usage notice (AppCopy.NOTICE); also the boundary/privacy explainer behind the Private DNS warning. */
    private void showNoticeDialog() {
        LinearLayout col = dialogColumn();
        TextView code = new TextView(this);
        code.setText(AppCopy.NOTICE_CODE);
        code.setTextColor(UiPalette.TEXT_MUTED);
        code.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        code.setTypeface(Typeface.MONOSPACE);
        col.addView(code);
        addNoticeClauses(col);
        new AlertDialog.Builder(this)
                .setTitle("使用聲明")
                .setView(scrollOf(col))
                .setPositiveButton("了解", null)
                .show();
    }

    private void showAboutDialog() {
        LinearLayout col = dialogColumn();
        col.addView(reportHeader("01 · 版本資訊", "VERSION"));
        addReportRow(col, "版本", versionLabel(), true, dp(96));
        for (String line : AppCopy.VERSION_LINES) col.addView(bodyLine(line));

        col.addView(reportHeader("02 · 系統規格", "SPEC"), lpMatchWrap(0, dp(20), 0, dp(2)));
        String[][] spec = AppCopy.specRows(BlocklistEngine.getInstance().getActiveSnapshot().size());
        for (int i = 0; i < spec.length; i++) addReportRow(col, spec[i][0], spec[i][1], i == 0, dp(120));

        col.addView(reportHeader("03 · 使用聲明", AppCopy.NOTICE_CODE), lpMatchWrap(0, dp(20), 0, 0));
        addNoticeClauses(col);

        col.addView(reportHeader("04 · 隨機一句", "RANDOM"), lpMatchWrap(0, dp(20), 0, 0));
        for (String line : AppCopy.pickRandom(new java.util.Random(), 2)) col.addView(bodyLine(line));

        new AlertDialog.Builder(this)
                .setTitle("關於 AdShield")
                .setView(scrollOf(col))
                .setPositiveButton("知道了", null)
                .show();
    }

    @SuppressWarnings("deprecation") // versionCode is the only option below API 28
    private String versionLabel() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            long code = Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
            return pi.versionName + "（" + code + "）";
        } catch (PackageManager.NameNotFoundException e) {
            return "—";
        }
    }

    private String periodLabel() {
        switch (statsRange) {
            case TODAY: return "今日";
            case LAST_7_DAYS: return "近 7 日";
            case LAST_30_DAYS: return "近 30 日";
            default: return "全部保留";
        }
    }

    private LinearLayout dialogColumn() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(24), dp(8), dp(24), dp(8));
        return col;
    }

    private ScrollView scrollOf(View content) {
        ScrollView sv = new ScrollView(this);
        sv.addView(content);
        return sv;
    }

    /** Report-style section header: title on the left, a small monospace code on the right. */
    private LinearLayout reportHeader(String title, String code) {
        LinearLayout h = new LinearLayout(this);
        h.setOrientation(LinearLayout.HORIZONTAL);
        h.setGravity(Gravity.CENTER_VERTICAL);
        h.addView(cardTitle(title), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView c = new TextView(this);
        c.setText(code);
        c.setTextColor(UiPalette.TEXT_MUTED);
        c.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        c.setTypeface(Typeface.MONOSPACE);
        h.addView(c);
        return h;
    }

    /** Label | value row with a hairline above all but the first; an empty label spans the full width. */
    private void addReportRow(LinearLayout parent, String label, String value, boolean first, int labelWidth) {
        if (!first) parent.addView(hairline());
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(8), 0, dp(8));
        if (!label.isEmpty()) {
            TextView k = new TextView(this);
            k.setText(label);
            k.setTextColor(UiPalette.TEXT_SECONDARY);
            k.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            k.setPadding(0, 0, dp(8), 0);
            row.addView(k, new LinearLayout.LayoutParams(labelWidth, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        TextView v = new TextView(this);
        v.setText(value);
        v.setTextColor(UiPalette.TEXT_PRIMARY);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        v.setLineSpacing(0f, 1.2f);
        row.addView(v, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        parent.addView(row);
    }

    private TextView bodyLine(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(UiPalette.TEXT_SECONDARY);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        t.setLineSpacing(0f, 1.2f);
        t.setPadding(0, dp(6), 0, 0);
        return t;
    }

    private void addNoticeClauses(LinearLayout parent) {
        for (String[] clause : AppCopy.NOTICE) {
            TextView title = new TextView(this);
            title.setText(clause[0]);
            title.setTextColor(UiPalette.TEXT_PRIMARY);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            title.setTypeface(UiType.SEMIBOLD);
            parent.addView(title, lpMatchWrap(0, dp(12), 0, 0));
            parent.addView(bodyLine(clause[1]));
        }
    }

    private void promptTargetPackage() {
        BlocklistEngine engine = BlocklistEngine.getInstance();
        EditText input = new EditText(this);
        input.setHint("例如 com.example.app");
        input.setText(engine.getTargetPackage());
        input.setTextColor(UiPalette.TEXT_PRIMARY);
        input.setHintTextColor(UiPalette.TEXT_MUTED);
        input.setInputType(InputType.TYPE_TEXT_VARIATION_URI);
        input.setPadding(dp(20), dp(14), dp(20), dp(14));

        new AlertDialog.Builder(this)
                .setTitle("指定單一攔截 App 套件名")
                .setMessage("輸入要單獨過濾的 Android Package Name；留空則維持全機攔截。")
                .setView(input)
                .setPositiveButton("套用", (d, w) -> {
                    String pkg = input.getText().toString().trim();
                    if (pkg.isEmpty()) {
                        engine.setSingleAppTarget(this, false, "");
                    } else if (!pkg.contains(".")) {
                        Toast.makeText(this, "請輸入完整的套件名（例如 com.example.app）", Toast.LENGTH_SHORT).show();
                        return;
                    } else {
                        try {
                            getPackageManager().getPackageInfo(pkg, 0);
                        } catch (Exception notFound) {
                            Toast.makeText(this, "找不到已安裝套件：" + pkg + "（拒絕套用以免範圍不符）", Toast.LENGTH_LONG).show();
                            return;
                        }
                        engine.setSingleAppTarget(this, true, pkg);
                    }
                    AdShieldVpnService.reconfigureIfRunning(this);
                    refreshUi();
                })
                .setNeutralButton("改回全機", (d, w) -> {
                    engine.setSingleAppTarget(this, false, engine.getTargetPackage());
                    AdShieldVpnService.reconfigureIfRunning(this);
                    refreshUi();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showRulesManagerDialog() {
        BlocklistEngine engine = BlocklistEngine.getInstance();
        BlocklistEngine.RuleSnapshot snap = engine.getActiveSnapshot();
        boolean hasPrev = RuleUpdateManager.hasPreviousSnapshot(getFilesDir());
        // Also offered after a damaged download, where reset removes the damaged file
        boolean canReset = BlocklistEngine.SOURCE_MANUAL_UPDATE.equals(snap.source)
                || !RuleUpdateManager.getStoreNotice().isEmpty();

        List<String> opts = new ArrayList<>();
        opts.add("手動檢查規則更新（HTTPS）");
        opts.add("新增自訂黑名單（攔截網域）");
        opts.add("新增自訂白名單（放行網域）");
        opts.add("檢視／移除自訂黑名單（" + engine.getUserBlacklistCount() + "）");
        opts.add("檢視／移除自訂白名單（" + engine.getUserWhitelistCount() + "）");
        if (hasPrev) opts.add("回退上一版規則");
        if (canReset) opts.add("恢復內建離線規則");

        String[] options = opts.toArray(new String[0]);
        new AlertDialog.Builder(this)
                .setTitle("規則管理 · " + snap.version + "（" + snap.size() + " 條）")
                .setItems(options, (d, which) -> {
                    String picked = options[which];
                    if (picked.startsWith("手動檢查")) startManualRuleUpdateCheck();
                    else if (picked.startsWith("新增自訂黑名單")) promptAddDomain(true);
                    else if (picked.startsWith("新增自訂白名單")) promptAddDomain(false);
                    else if (picked.startsWith("檢視／移除自訂黑")) showRemoveRuleList(true);
                    else if (picked.startsWith("檢視／移除自訂白")) showRemoveRuleList(false);
                    else if (picked.startsWith("回退上一版")) performRollbackToPrevious();
                    else if (picked.startsWith("恢復內建")) performResetToBuiltIn();
                })
                .setNegativeButton("關閉", null)
                .show();
    }

    private void startManualRuleUpdateCheck() {
        final RuleUpdateManager.CancelToken token = new RuleUpdateManager.CancelToken();
        final AlertDialog loading = new AlertDialog.Builder(this)
                .setTitle("檢查規則更新")
                .setMessage("正在從官方 HTTPS 倉庫讀取 manifest.json…")
                .setNegativeButton("取消", (d, w) -> token.cancel())
                .setOnCancelListener(d -> token.cancel())
                .show();

        new Thread(() -> {
            try {
                RuleUpdateManager.Manifest m = RuleUpdateManager.fetchManifest(
                        RuleUpdateManager.DEFAULT_MANIFEST_URL, token);
                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    loading.dismiss();
                    showManifestConfirmDialog(m);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    loading.dismiss();
                    String msg = token.isCancelled() ? "已取消檢查"
                            : ("檢查失敗：" + e.getMessage() + "\n" + AppCopy.TOAST_UPDATE_FAILED);
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                });
            }
        }, "AdShield-RuleCheck").start();
    }

    private void showManifestConfirmDialog(RuleUpdateManager.Manifest m) {
        BlocklistEngine.RuleSnapshot cur = BlocklistEngine.getInstance().getActiveSnapshot();
        String hashPrefix = m.sha256.length() >= 12 ? m.sha256.substring(0, 12) : m.sha256;
        String summary = "目前版本：" + cur.version + "（" + cur.size() + " 條）\n"
                + "最新版本：" + m.version + "（" + m.ruleCount + " 條，+" + m.added + " / -" + m.removed + "）\n"
                + "檔案大小：" + m.sizeBytes + " bytes\n"
                + "SHA-256 校驗：" + hashPrefix + "…\n"
                + (m.notes.isEmpty() ? "" : ("\n說明：" + m.notes + "\n"))
                + "\n套用過程將熱切換規則，無需中斷 VPN。";

        new AlertDialog.Builder(this)
                .setTitle("確認下載並更新規則")
                .setMessage(summary)
                .setPositiveButton("確認下載並套用", (d, w) -> startRuleDownload(m))
                .setNegativeButton("取消", null)
                .show();
    }

    private void startRuleDownload(RuleUpdateManager.Manifest m) {
        final RuleUpdateManager.CancelToken token = new RuleUpdateManager.CancelToken();
        final AlertDialog progress = new AlertDialog.Builder(this)
                .setTitle("下載並驗證規則")
                .setMessage("正在下載 " + m.version + " 並校驗 SHA-256…")
                .setNegativeButton("取消", (d, w) -> token.cancel())
                .setOnCancelListener(d -> token.cancel())
                .show();

        new Thread(() -> {
            try {
                BlocklistEngine.RuleSnapshot snap = RuleUpdateManager.downloadAndApply(
                        getFilesDir(), m, token);
                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    progress.dismiss();
                    Toast.makeText(this, "規則已熱更新至 " + snap.version + "（" + snap.size() + " 條）\n"
                            + AppCopy.TOAST_HOT_SWAP, Toast.LENGTH_LONG).show();
                    refreshUi();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    progress.dismiss();
                    String msg = token.isCancelled() ? "已取消下載，維持原規則"
                            : ("更新失敗（維持原規則）：" + e.getMessage() + "\n" + AppCopy.TOAST_UPDATE_FAILED);
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                });
            }
        }, "AdShield-RuleDownload").start();
    }

    // Off the UI thread: both wait for a running update and touch the disk.
    private void performRollbackToPrevious() {
        new Thread(() -> {
            String msg;
            try {
                BlocklistEngine.RuleSnapshot snap = RuleUpdateManager.rollbackToPrevious(getFilesDir());
                msg = "已回退至上一版規則：" + snap.version + "（" + snap.size() + " 條）\n" + AppCopy.TOAST_ROLLBACK;
            } catch (Exception e) {
                msg = "回退失敗（維持原規則）：" + e.getMessage();
            }
            showRuleStoreResult(msg);
        }, "AdShield-RuleRollback").start();
    }

    private void performResetToBuiltIn() {
        new Thread(() -> {
            String msg;
            try {
                RuleUpdateManager.resetToBuiltIn(getFilesDir());
                msg = "已恢復內建離線規則（" + BlocklistEngine.getInstance().getBuiltInSnapshot().size() + " 條）\n"
                        + AppCopy.TOAST_RESET;
            } catch (Exception e) {
                msg = "恢復失敗（維持原規則）：" + e.getMessage();
            }
            showRuleStoreResult(msg);
        }, "AdShield-RuleReset").start();
    }

    private void showRuleStoreResult(String msg) {
        runOnUiThread(() -> {
            if (isFinishing()) return;
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            refreshUi();
        });
    }

    private void promptAddDomain(boolean isBlacklist) {
        EditText input = new EditText(this);
        input.setHint("例如 ads.example.com");
        input.setTextColor(UiPalette.TEXT_PRIMARY);
        input.setHintTextColor(UiPalette.TEXT_MUTED);
        input.setInputType(InputType.TYPE_TEXT_VARIATION_URI);
        input.setPadding(dp(20), dp(14), dp(20), dp(14));

        new AlertDialog.Builder(this)
                .setTitle(isBlacklist ? "新增自訂黑名單" : "新增自訂白名單")
                .setView(input)
                .setPositiveButton("新增", (d, w) -> {
                    addUserRule(input.getText().toString(), isBlacklist);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showRemoveRuleList(boolean isBlacklist) {
        BlocklistEngine engine = BlocklistEngine.getInstance();
        List<String> list = new ArrayList<>(
                isBlacklist ? engine.getUserBlacklistSnapshot() : engine.getUserWhitelistSnapshot());
        Collections.sort(list);
        if (list.isEmpty()) {
            Toast.makeText(this, isBlacklist ? "目前沒有自訂黑名單" : "目前沒有自訂白名單", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] items = list.toArray(new String[0]);
        new AlertDialog.Builder(this)
                .setTitle(isBlacklist ? "點選移除自訂黑名單" : "點選移除自訂白名單")
                .setItems(items, (d, which) -> {
                    String target = items[which];
                    if (isBlacklist) engine.removeFromBlacklist(this, target);
                    else engine.removeFromWhitelist(this, target);
                    Toast.makeText(this, "已移除：" + target, Toast.LENGTH_SHORT).show();
                    refreshUi();
                })
                .setNegativeButton("關閉", null)
                .show();
    }

    private LinearLayout makeCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(glass(dp(16), dp(1)));
        return card;
    }

    /** Static soft glass: top-lit translucent fill, faint edge, 1dp sheen on the top edge. No blur. */
    private Drawable glass(int radiusPx, int edgePx) {
        GradientDrawable body = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{UiPalette.GLASS_TOP, UiPalette.GLASS_BOTTOM});
        body.setCornerRadius(radiusPx);
        if (edgePx > 0) body.setStroke(edgePx, UiPalette.GLASS_EDGE);
        GradientDrawable sheen = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{0x00FFFFFF, UiPalette.GLASS_SHEEN, 0x00FFFFFF});
        LayerDrawable ld = new LayerDrawable(new Drawable[]{body, sheen});
        ld.setLayerHeight(1, dp(1));
        ld.setLayerInsetLeft(1, radiusPx);
        ld.setLayerInsetRight(1, radiusPx);
        return ld;
    }

    /** Pre-blurred light spot (radial gradient) the glass panels sit over. */
    private GradientDrawable glow(int color, float cx, float cy, int radiusPx) {
        GradientDrawable g = new GradientDrawable();
        g.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        g.setGradientCenter(cx, cy);
        g.setGradientRadius(radiusPx);
        g.setColors(new int[]{color, color & 0x00FFFFFF});
        return g;
    }

    private GradientDrawable roundRect(int fill, int stroke, int radiusPx, int strokePx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.RECTANGLE);
        gd.setColor(fill);
        gd.setCornerRadius(radiusPx);
        if (strokePx > 0) {
            gd.setStroke(strokePx, stroke);
        }
        return gd;
    }

    private GradientDrawable circle(int fill, int stroke, int strokePx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL);
        gd.setColor(fill);
        if (strokePx > 0) {
            gd.setStroke(strokePx, stroke);
        }
        return gd;
    }

    /** "ⓘ 統計口徑與細項" link; the dialog reads the text on tap so it shows the latest refresh. */
    private TextView makeMetaLink(java.util.function.Supplier<String> text) {
        TextView link = new TextView(this);
        link.setText("ⓘ 統計口徑與細項");
        link.setTextColor(UiPalette.TEXT_SECONDARY);
        link.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        link.setGravity(Gravity.CENTER);
        link.setMinimumHeight(dp(48));
        link.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle("統計口徑與細項")
                .setMessage(text.get())
                .setPositiveButton("知道了", null)
                .show());
        return link;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private LinearLayout.LayoutParams lpMatchWrap(int l, int t, int r, int b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(l, t, r, b);
        return lp;
    }

    private LinearLayout.LayoutParams lpWrap(int l, int t, int r, int b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(l, t, r, b);
        return lp;
    }
}
