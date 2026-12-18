package com.tracedebug;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/** Trace debug 主界面：扫描连接 → 认证 → DIS / TFT / MCU 固件写入。 */
public final class MainActivity extends Activity implements VehicleBleClient.Listener {
    private static final int REQUEST_PERMISSIONS = 2001;
    private static final int REQUEST_PICK_FIRMWARE = 2002;
    private static final long SCAN_DURATION_MS = 8000;
    private static final int LOG_CHAR_LIMIT = 40000;
    private static final String PREFS = "ninebot_flash";
    private static final String PREF_DISCLAIMER = "disclaimer_accepted";

    private static final int BG = 0xFFF4F5F7;
    private static final int CARD = 0xFFFFFFFF;
    private static final int CARD_SOFT = 0xFFF1F2F5;
    private static final int BORDER = 0xFFE3E6EC;
    private static final int TEXT = 0xFF171A21;
    private static final int TEXT_SOFT = 0xFF444B59;
    private static final int MUTED = 0xFF8A90A0;
    private static final int ACCENT = 0xFFFF4D5E;
    private static final int ACCENT_PRESSED = 0xFFE63B4C;
    private static final int ACCENT_DEEP = 0xFFD8364A;
    private static final int ACCENT_TINT = 0xFFFFEEF0;
    private static final int ACCENT_BORDER = 0xFFFFC4CB;
    private static final int GREEN = 0xFF1FA866;
    private static final int GREEN_TINT = 0xFFE6F6EE;

    private enum Board {
        DIS("DIS", "仪表 DIS", "目标板 0x01 · 128 字节定长帧"),
        TFT("TFT", "仪表 TFT", "目标板 0x23 · MD5 校验 · 断点续传"),
        MCU("MCU", "MCU 主控", "目标板 0x02 / 0x20 / 0x21 · 售后 IAP 引擎");

        final String tag;
        final String title;
        final String subtitle;

        Board(String tag, String title, String subtitle) {
            this.tag = tag;
            this.title = title;
            this.subtitle = subtitle;
        }
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable finishScanRunnable = this::finishScan;
    private final Map<String, ScanHit> scanHits = new LinkedHashMap<>();
    private final FirmwareSlot[] slots = new FirmwareSlot[Board.values().length];
    private final List<TextView> mcuAddressSegments = new ArrayList<>();
    private final List<TextView> mcuSchemeSegments = new ArrayList<>();

    private BluetoothAdapter adapter;
    private VehicleBleClient client;
    private PairingKeyStore keyStore;
    private SharedPreferences prefs;

    private TextView statusDot;
    private TextView statusText;
    private TextView connectionPill;
    private TextView deviceNameView;
    private TextView deviceMetaView;
    private Button scanButton;
    private Button disconnectButton;
    private Button pairButton;
    private ProgressBar scanIndicator;
    private TextView mcuProbeInfo;
    private TextView progressTitle;
    private TextView progressPercent;
    private TextView progressDetail;
    private ProgressBar progressBar;
    private LinearLayout progressCard;
    private TextView logView;
    private LinearLayout logBody;
    private TextView logToggle;
    private TextView footerView;

    private boolean scanning;
    private boolean connected;
    private boolean authenticated;
    private boolean otaInProgress;
    private boolean probeInProgress;
    private boolean pairingInProgress;
    private VehicleBleClient.Identity currentIdentity;
    private String selectedAddress;
    private String deviceBaseMeta = "点击「扫描车辆」开始";
    private Dialog disclaimerDialog;
    private int mcuTargetAddress = 0x02;
    private int mcuScheme = VehicleBleClient.MCU_MODE_AUTO;
    private FirmwareSlot pickingSlot;
    private long otaStartedAtMs;
    private long otaLastAtMs;
    private int otaLastPacket;
    private double otaSmoothedMsPerPacket;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        BluetoothManager manager = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        adapter = manager == null ? null : manager.getAdapter();
        keyStore = new PairingKeyStore(this);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        client = new VehicleBleClient(this, this);
        VehicleModelCatalog.loadBundled(this);
        setContentView(createContentView());
        setLightSystemBars();
        applyCachedCatalog();
        syncCatalog();
        refreshControls();
        if (savedInstanceState == null && !prefs.getBoolean(PREF_DISCLAIMER, false)) {
            footerView.postDelayed(this::showDisclaimer, 250);
        }
    }

    /** 白色主题下状态栏 / 导航栏使用深色图标。 */
    @SuppressWarnings("deprecation")
    private void setLightSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                controller.setSystemBarsAppearance(light, light);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }
    }

    // ------------------------------------------------------------------ UI

    private View createContentView() {
        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setBackgroundColor(BG);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(12), dp(16), dp(28));
        scroll.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        shell.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        root.addView(createHeader());
        root.addView(createDeviceCard());
        root.addView(createSectionLabel("固件刷写", "认证后可写入 · 固件由本机选择 · 写入需两次确认"));

        for (Board board : Board.values()) {
            FirmwareSlot slot = new FirmwareSlot(board);
            slots[board.ordinal()] = slot;
            View card = createBoardCard(slot);
            root.addView(card, cardParams(10));
        }

        root.addView(createProgressCard());
        root.addView(createLogCard());

        footerView = text("", 11, MUTED);
        footerView.setGravity(Gravity.CENTER);
        footerView.setPadding(0, dp(18), 0, 0);
        root.addView(footerView);
        renderFooter();
        return shell;
    }

    private void renderFooter() {
        String catalog = "车型表 " + VehicleModelCatalog.source() + " · " + VehicleModelCatalog.size() + " 条";
        if ("远程".equals(VehicleModelCatalog.source()) && !VehicleModelCatalog.updated().isEmpty()) {
            catalog += " · " + VehicleModelCatalog.updated();
        }
        String report = GitHubBridge.isConfigured() ? "" : " · 未配置上报 Token";
        footerView.setText(catalog + " · v" + BuildConfig.VERSION_NAME + report);
    }

    private static final String PREF_CATALOG_JSON = "catalog_json";
    private static final String PREF_REPORTED = "reported_serials";

    private void applyCachedCatalog() {
        String cached = prefs.getString(PREF_CATALOG_JSON, null);
        if (cached != null) {
            VehicleModelCatalog.applyRemote(cached);
            VehicleModelCatalog.markSource("缓存");
        }
        renderFooter();
    }

    /** 从公开 Gist 拉取最新车型表（无需 Token）；失败时静默沿用缓存或内置表。 */
    private void syncCatalog() {
        new Thread(() -> {
            try {
                String json = GitHubBridge.fetchCatalogJson();
                runOnUiThread(() -> {
                    if (VehicleModelCatalog.applyRemote(json)) {
                        prefs.edit().putString(PREF_CATALOG_JSON, json).apply();
                        log("[CATALOG] 已从仓库更新车型表 v" + VehicleModelCatalog.version()
                                + "（" + VehicleModelCatalog.size() + " 条）");
                    } else {
                        log("[CATALOG] 仓库车型表格式无效，沿用当前版本");
                    }
                    renderFooter();
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    log("[CATALOG] 拉取车型表失败：" + safeMessage(error));
                    renderFooter();
                });
            }
        }, "catalog-sync").start();
    }

    /**
     * 用户选择连接疑似车型设备后上报车型：只上报车型表里**没有**收录代号的设备，
     * 前 4 位已能匹配到车型的不再上报；同一 SN 只上报一次。
     */
    private void reportModelAsync(ScanHit hit) {
        if (!GitHubBridge.isConfigured() || hit.advertisedName == null) return;
        String serial = hit.advertisedName;
        String code = VehicleModelCatalog.codeOf(serial);
        if (VehicleModelCatalog.displayName(serial) != null) return;
        Set<String> reported = prefs.getStringSet(PREF_REPORTED, new LinkedHashSet<>());
        if (reported.contains(serial)) return;
        new Thread(() -> {
            try {
                String url = GitHubBridge.reportUnknownModel(serial, code, hit.rssi);
                Set<String> next = new LinkedHashSet<>(prefs.getStringSet(PREF_REPORTED, new LinkedHashSet<>()));
                next.add(serial);
                prefs.edit().putStringSet(PREF_REPORTED, next).apply();
                runOnUiThread(() -> log("[REPORT] 已上报未知车型 (" + code + ") → " + url));
            } catch (Exception error) {
                runOnUiThread(() -> log("[REPORT] 车型上报失败：" + safeMessage(error)));
            }
        }, "model-report").start();
    }

    private View createHeader() {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(0, dp(6), 0, dp(14));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        header.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView title = text("Trace debug", 26, TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titles.addView(title);
        TextView subtitle = text("DIS · TFT · MCU 固件写入工具", 12, MUTED);
        subtitle.setPadding(0, dp(2), 0, 0);
        titles.addView(subtitle);

        connectionPill = text("未连接", 12, MUTED);
        connectionPill.setTypeface(Typeface.DEFAULT_BOLD);
        connectionPill.setGravity(Gravity.CENTER);
        connectionPill.setPadding(dp(12), dp(6), dp(12), dp(6));
        connectionPill.setBackground(rounded(CARD_SOFT, BORDER, 99));
        header.addView(connectionPill);
        return header;
    }

    private View createDeviceCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        card.setBackground(rounded(CARD, BORDER, 20));

        LinearLayout nameRow = new LinearLayout(this);
        nameRow.setOrientation(LinearLayout.HORIZONTAL);
        nameRow.setGravity(Gravity.CENTER_VERTICAL);
        card.addView(nameRow);

        deviceNameView = text("未连接车辆", 18, TEXT);
        deviceNameView.setTypeface(Typeface.DEFAULT_BOLD);
        nameRow.addView(deviceNameView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        statusDot = text("●", 12, MUTED);
        statusDot.setPadding(dp(8), 0, dp(6), 0);
        nameRow.addView(statusDot);

        deviceMetaView = text("点击「扫描车辆」开始", 12, MUTED);
        deviceMetaView.setPadding(0, dp(3), 0, 0);
        card.addView(deviceMetaView);

        statusText = text("等待连接", 13, TEXT_SOFT);
        statusText.setPadding(0, dp(12), 0, 0);
        card.addView(statusText);

        scanIndicator = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        scanIndicator.setIndeterminate(true);
        scanIndicator.setIndeterminateTintList(ColorStateList.valueOf(ACCENT));
        scanIndicator.setProgressBackgroundTintList(ColorStateList.valueOf(BORDER));
        LinearLayout.LayoutParams indicatorParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(3));
        indicatorParams.topMargin = dp(10);
        scanIndicator.setVisibility(View.GONE);
        card.addView(scanIndicator, indicatorParams);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams actionsParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        actionsParams.topMargin = dp(12);
        card.addView(actions, actionsParams);

        scanButton = button("扫描车辆", Style.PRIMARY);
        scanButton.setOnClickListener(view -> startScan());
        LinearLayout.LayoutParams scanParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        scanParams.rightMargin = dp(8);
        actions.addView(scanButton, scanParams);

        disconnectButton = button("断开", Style.SECONDARY);
        disconnectButton.setOnClickListener(view -> client.disconnect());
        LinearLayout.LayoutParams disconnectParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.42f);
        actions.addView(disconnectButton, disconnectParams);

        pairButton = button("临时配对认证", Style.ACCENT_OUTLINE);
        pairButton.setVisibility(View.GONE);
        pairButton.setOnClickListener(view -> confirmPairing());
        LinearLayout.LayoutParams pairParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        pairParams.topMargin = dp(8);
        card.addView(pairButton, pairParams);
        return card;
    }

    private View createBoardCard(FirmwareSlot slot) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(14), dp(14), dp(14));
        card.setBackground(rounded(CARD, BORDER, 20));
        slot.card = card;

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        card.addView(head);

        TextView tag = text(slot.board.tag, 11, ACCENT);
        tag.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tag.setPadding(dp(8), dp(3), dp(8), dp(3));
        tag.setBackground(rounded(ACCENT_TINT, ACCENT_BORDER, 8));
        LinearLayout.LayoutParams tagParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tagParams.rightMargin = dp(10);
        head.addView(tag, tagParams);

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        head.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        titles.addView(text(slot.board.title, 15, TEXT, true));
        TextView subtitle = text(slot.board.subtitle, 11, MUTED);
        subtitle.setPadding(0, dp(1), 0, 0);
        titles.addView(subtitle);

        LinearLayout fileBox = new LinearLayout(this);
        fileBox.setOrientation(LinearLayout.HORIZONTAL);
        fileBox.setGravity(Gravity.CENTER_VERTICAL);
        fileBox.setPadding(dp(12), dp(10), dp(12), dp(10));
        fileBox.setBackground(rounded(CARD_SOFT, BORDER, 14));
        fileBox.setClickable(true);
        fileBox.setFocusable(true);
        fileBox.setOnClickListener(view -> pickFirmware(slot));
        LinearLayout.LayoutParams fileBoxParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fileBoxParams.topMargin = dp(12);
        card.addView(fileBox, fileBoxParams);

        LinearLayout fileText = new LinearLayout(this);
        fileText.setOrientation(LinearLayout.VERTICAL);
        fileBox.addView(fileText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        slot.fileNameView = text("未选择固件", 13, TEXT_SOFT);
        fileText.addView(slot.fileNameView);
        slot.fileMetaView = text("点击选择 .bin 镜像", 11, MUTED);
        slot.fileMetaView.setPadding(0, dp(2), dp(8), 0);
        fileText.addView(slot.fileMetaView);

        slot.selectButton = button("选择", Style.SECONDARY);
        slot.selectButton.setTextSize(13);
        slot.selectButton.setOnClickListener(view -> pickFirmware(slot));
        fileBox.addView(slot.selectButton, new LinearLayout.LayoutParams(dp(72), dp(36)));

        if (slot.board == Board.MCU) {
            card.addView(createMcuOptions(slot));
        }

        slot.writeButton = button("写入 " + slot.board.tag + " 固件", Style.PRIMARY);
        slot.writeButton.setOnClickListener(view -> confirmWrite(slot));
        LinearLayout.LayoutParams writeParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        writeParams.topMargin = dp(12);
        card.addView(slot.writeButton, writeParams);
        return card;
    }

    private View createMcuOptions(FirmwareSlot slot) {
        LinearLayout options = new LinearLayout(this);
        options.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams optionsParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        optionsParams.topMargin = dp(12);

        LinearLayout addressRow = new LinearLayout(this);
        addressRow.setOrientation(LinearLayout.HORIZONTAL);
        addressRow.setGravity(Gravity.CENTER_VERTICAL);
        options.addView(addressRow);
        TextView addressLabel = text("目标地址", 12, MUTED);
        addressRow.addView(addressLabel, new LinearLayout.LayoutParams(dp(60), ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout addressSegments = createSegmented(
                new String[]{"0x02", "0x20", "0x21"}, mcuAddressSegments, 0,
                index -> mcuTargetAddress = VehicleBleClient.MCU_ADDRESS_CANDIDATES[index]);
        LinearLayout.LayoutParams segParams = new LinearLayout.LayoutParams(0, dp(34), 1f);
        segParams.rightMargin = dp(8);
        addressRow.addView(addressSegments, segParams);
        Button probe = button("探测", Style.SECONDARY);
        probe.setTextSize(13);
        probe.setOnClickListener(view -> probeMcuAddress());
        addressRow.addView(probe, new LinearLayout.LayoutParams(dp(64), dp(34)));

        LinearLayout schemeRow = new LinearLayout(this);
        schemeRow.setOrientation(LinearLayout.HORIZONTAL);
        schemeRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams schemeRowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        schemeRowParams.topMargin = dp(8);
        options.addView(schemeRow, schemeRowParams);
        schemeRow.addView(text("刷写方案", 12, MUTED), new LinearLayout.LayoutParams(dp(60), ViewGroup.LayoutParams.WRAP_CONTENT));
        schemeRow.addView(createSegmented(
                new String[]{"自动", "机械师2", "N370C"}, mcuSchemeSegments, 0,
                index -> mcuScheme = index == 1 ? VehicleBleClient.MCU_MODE_MAXXIM
                        : index == 2 ? VehicleBleClient.MCU_MODE_N370C
                        : VehicleBleClient.MCU_MODE_AUTO), new LinearLayout.LayoutParams(0, dp(34), 1f));

        mcuProbeInfo = text("", 11, MUTED);
        mcuProbeInfo.setVisibility(View.GONE);
        mcuProbeInfo.setPadding(dp(4), dp(8), 0, 0);
        options.addView(mcuProbeInfo);
        return options;
    }

    private interface SegmentSelect {
        void onSelect(int index);
    }

    private LinearLayout createSegmented(
            String[] labels,
            List<TextView> targets,
            int selected,
            SegmentSelect onSelect
    ) {
        LinearLayout group = new LinearLayout(this);
        group.setOrientation(LinearLayout.HORIZONTAL);
        group.setBackground(rounded(CARD_SOFT, BORDER, 10));
        group.setPadding(dp(3), dp(3), dp(3), dp(3));
        targets.clear();
        for (int index = 0; index < labels.length; index++) {
            final int chosen = index;
            TextView segment = text(labels[index], 12, MUTED);
            segment.setGravity(Gravity.CENTER);
            segment.setPadding(0, 0, 0, 0);
            segment.setOnClickListener(view -> {
                onSelect.onSelect(chosen);
                renderSegments(targets, chosen);
            });
            targets.add(segment);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            if (index > 0) params.leftMargin = dp(3);
            group.addView(segment, params);
        }
        renderSegments(targets, selected);
        return group;
    }

    private void renderSegments(List<TextView> segments, int selected) {
        boolean enabled = authenticated && !isBusy();
        for (int index = 0; index < segments.size(); index++) {
            TextView segment = segments.get(index);
            boolean active = index == selected;
            segment.setTextColor(active ? TEXT : enabled ? TEXT_SOFT : MUTED);
            segment.setTypeface(Typeface.DEFAULT, active ? Typeface.BOLD : Typeface.NORMAL);
            segment.setBackground(active ? rounded(0xFFFFFFFF, 0xFFD5DAE3, 8) : null);
            segment.setAlpha(enabled ? 1f : 0.5f);
        }
    }

    private void refreshMcuSegments() {
        int addressIndex = 0;
        for (int index = 0; index < VehicleBleClient.MCU_ADDRESS_CANDIDATES.length; index++) {
            if (VehicleBleClient.MCU_ADDRESS_CANDIDATES[index] == mcuTargetAddress) addressIndex = index;
        }
        renderSegments(mcuAddressSegments, addressIndex);
        int schemeIndex = mcuScheme == VehicleBleClient.MCU_MODE_MAXXIM ? 1
                : mcuScheme == VehicleBleClient.MCU_MODE_N370C ? 2 : 0;
        renderSegments(mcuSchemeSegments, schemeIndex);
    }

    private View createProgressCard() {
        progressCard = new LinearLayout(this);
        progressCard.setOrientation(LinearLayout.VERTICAL);
        progressCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        progressCard.setBackground(rounded(CARD, ACCENT_BORDER, 20));
        progressCard.setVisibility(View.GONE);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        progressCard.addView(head);
        progressTitle = text("正在写入", 14, TEXT, true);
        head.addView(progressTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        progressPercent = text("0%", 26, ACCENT);
        progressPercent.setTypeface(Typeface.DEFAULT_BOLD);
        head.addView(progressPercent);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setProgressTintList(ColorStateList.valueOf(ACCENT));
        progressBar.setProgressBackgroundTintList(ColorStateList.valueOf(0xFFE3E6EC));
        LinearLayout.LayoutParams barParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(6));
        barParams.topMargin = dp(10);
        progressCard.addView(progressBar, barParams);

        progressDetail = text("", 12, MUTED);
        progressDetail.setPadding(0, dp(8), 0, 0);
        progressCard.addView(progressDetail, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return progressCard;
    }

    private View createLogCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        card.setBackground(rounded(CARD, BORDER, 20));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        card.addView(head);
        head.addView(text("运行记录", 13, TEXT, true), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button clear = button("清空", Style.SECONDARY);
        clear.setTextSize(12);
        clear.setOnClickListener(view -> logView.setText(""));
        LinearLayout.LayoutParams clearParams = new LinearLayout.LayoutParams(dp(52), dp(30));
        clearParams.rightMargin = dp(6);
        head.addView(clear, clearParams);
        logToggle = text("展开 ⌄", 12, MUTED);
        logToggle.setPadding(dp(6), dp(6), 0, dp(6));
        head.addView(logToggle);

        logBody = new LinearLayout(this);
        logBody.setOrientation(LinearLayout.VERTICAL);
        logBody.setVisibility(View.GONE);
        head.setOnClickListener(view -> {
            boolean expand = logBody.getVisibility() != View.VISIBLE;
            logBody.setVisibility(expand ? View.VISIBLE : View.GONE);
            logToggle.setText(expand ? "收起 ⌃" : "展开 ⌄");
        });
        logToggle.setOnClickListener(view -> head.performClick());

        logView = text("", 11, TEXT_SOFT);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextIsSelectable(true);
        logView.setLineSpacing(dp(2), 1f);
        logView.setPadding(dp(12), dp(10), dp(12), dp(10));
        logView.setBackground(rounded(0xFFFAFAFB, BORDER, 12));
        logView.setMinHeight(dp(80));
        LinearLayout.LayoutParams logParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        logParams.topMargin = dp(8);
        logBody.addView(logView, logParams);
        card.addView(logBody);
        return card;
    }

    // --------------------------------------------------------------- widgets

    private enum Style { PRIMARY, SECONDARY, ACCENT_OUTLINE }

    private TextView text(String value, int sizeSp, int color) {
        return text(value, sizeSp, color, false);
    }

    private TextView text(String value, int sizeSp, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(sizeSp);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return view;
    }

    private Button button(String label, Style style) {
        Button view = new Button(this);
        view.setText(label);
        view.setAllCaps(false);
        view.setTextSize(14);
        view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        view.setGravity(Gravity.CENTER);
        view.setMinHeight(0);
        view.setMinimumHeight(0);
        view.setMinWidth(0);
        view.setMinimumWidth(0);
        view.setPadding(dp(12), 0, dp(12), 0);
        view.setStateListAnimator(null);
        int fill;
        int fillPressed;
        int stroke;
        int textColor;
        int disabledText;
        int disabledFill;
        switch (style) {
            case PRIMARY:
                fill = ACCENT;
                fillPressed = ACCENT_PRESSED;
                stroke = ACCENT_PRESSED;
                textColor = 0xFFFFFFFF;
                disabledText = 0xFFB98A90;
                disabledFill = 0xFFF8DDE0;
                break;
            case ACCENT_OUTLINE:
                fill = ACCENT_TINT;
                fillPressed = 0xFFFFE2E6;
                stroke = ACCENT_BORDER;
                textColor = 0xFFD8364A;
                disabledText = 0xFFD9A4AC;
                disabledFill = 0xFFFAF1F2;
                break;
            default:
                fill = CARD_SOFT;
                fillPressed = 0xFFE6E8EE;
                stroke = BORDER;
                textColor = TEXT;
                disabledText = 0xFFA6ACB8;
                disabledFill = 0xFFEEEFF2;
        }
        StateListDrawable background = new StateListDrawable();
        background.addState(new int[]{-android.R.attr.state_enabled}, rounded(disabledFill, BORDER, 12));
        background.addState(new int[]{android.R.attr.state_pressed}, rounded(fillPressed, stroke, 12));
        background.addState(new int[]{}, rounded(fill, stroke, 12));
        view.setBackground(background);
        view.setTextColor(new ColorStateList(
                new int[][]{new int[]{-android.R.attr.state_enabled}, new int[]{}},
                new int[]{disabledText, textColor}));
        return view;
    }

    private GradientDrawable rounded(int fill, int stroke, int radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(radiusDp));
        drawable.setStroke(dp(1), stroke);
        return drawable;
    }

    private LinearLayout createSectionLabel(String title, String hint) {
        LinearLayout section = new LinearLayout(this);
        section.setOrientation(LinearLayout.VERTICAL);
        section.setPadding(dp(4), dp(20), 0, dp(10));
        section.addView(text(title, 13, TEXT_SOFT, true));
        TextView hintView = text(hint, 11, MUTED);
        hintView.setPadding(0, dp(2), 0, 0);
        section.addView(hintView);
        return section;
    }

    private LinearLayout.LayoutParams cardParams(int topMarginDp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(topMarginDp);
        return params;
    }

    private void showDisclaimer() {
        if (isFinishing() || isDestroyed()) return;
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(22), dp(20), dp(22), dp(18));
        card.setBackground(rounded(0xFFFFFFFF, BORDER, 22));

        card.addView(text("使用前须知", 11, ACCENT, true));
        TextView title = text("固件写入免责声明", 22, TEXT, true);
        title.setPadding(0, dp(6), 0, dp(12));
        card.addView(title);
        TextView body = text(
                "本工具仅用于个人设备的调试与维护，固件完全由你自行提供。"
                        + "写入前请确认车型、目标板与固件版本一致；误刷可能导致仪表或车辆不可用、失去保修，"
                        + "MCU 刷坏无法通过蓝牙恢复，需拆机重烧。刷写期间保持车辆上电，不要锁车或断开蓝牙。"
                        + "一切后果由使用者自行承担。",
                14, TEXT_SOFT);
        body.setLineSpacing(dp(4), 1f);
        card.addView(body);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        rowParams.topMargin = dp(18);
        card.addView(row, rowParams);
        Button exit = button("退出", Style.SECONDARY);
        exit.setOnClickListener(view -> finishAndRemoveTask());
        LinearLayout.LayoutParams exitParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.36f);
        exitParams.rightMargin = dp(8);
        row.addView(exit, exitParams);
        Button accept = button("我已知晓", Style.PRIMARY);
        accept.setOnClickListener(view -> {
            prefs.edit().putBoolean(PREF_DISCLAIMER, true).apply();
            disclaimerDialog.dismiss();
        });
        row.addView(accept, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCancelable(false);
        dialog.setContentView(card);
        disclaimerDialog = dialog;
        dialog.setOnShowListener(ignored -> styleDialogWindow(dialog));
        dialog.show();
    }

    private void styleDialogWindow(Dialog dialog) {
        Window window = dialog.getWindow();
        if (window == null) return;
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        WindowManager.LayoutParams params = window.getAttributes();
        params.dimAmount = 0.7f;
        window.setAttributes(params);
        int width = Math.min(dp(420), Math.round(getResources().getDisplayMetrics().widthPixels * 0.92f));
        window.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    // -------------------------------------------------------------- scanning

    private void startScan() {
        if (adapter == null) {
            setStatus("此设备没有可用的蓝牙适配器");
            return;
        }
        if (!hasPermissions()) {
            requestPermissions(requiredPermissions(), REQUEST_PERMISSIONS);
            return;
        }
        if (!adapter.isEnabled()) {
            setStatus("请先开启系统蓝牙");
            return;
        }
        if (scanning) return;
        handler.removeCallbacks(finishScanRunnable);
        scanHits.clear();
        scanning = true;
        setStatus("扫描中，请让车辆仪表保持通电…");
        refreshControls();
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build();
        try {
            adapter.getBluetoothLeScanner().startScan(null, settings, scanCallback);
        } catch (SecurityException error) {
            scanning = false;
            setStatus("蓝牙扫描权限被系统拒绝");
            refreshControls();
            return;
        }
        handler.postDelayed(finishScanRunnable, SCAN_DURATION_MS);
    }

    private void finishScan() {
        if (!scanning) return;
        handler.removeCallbacks(finishScanRunnable);
        scanning = false;
        try {
            adapter.getBluetoothLeScanner().stopScan(scanCallback);
        } catch (Exception ignored) {
        }
        refreshControls();
        if (scanHits.isEmpty()) {
            setStatus("没有扫描到蓝牙设备，请靠近车辆后重试");
            return;
        }
        List<ScanHit> vehicles = new ArrayList<>();
        for (ScanHit hit : scanHits.values()) {
            if (hit.isVehicleCandidate()) vehicles.add(hit);
        }
        vehicles.sort(Comparator.comparingInt((ScanHit hit) -> -hit.rssi));
        if (vehicles.size() == 1) {
            connect(vehicles.get(0));
            return;
        }
        if (vehicles.isEmpty()) {
            setStatus("未识别到九号车辆，请在列表中手动选择");
        } else {
            setStatus("扫描完成，请选择车辆");
        }
        showDevicePicker(vehicles);
    }

    private void showDevicePicker(List<ScanHit> vehicles) {
        List<ScanHit> all = new ArrayList<>(scanHits.values());
        all.sort(Comparator.comparingInt((ScanHit hit) -> -hit.rssi));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(18), dp(18), dp(14));
        card.setBackground(rounded(0xFFFFFFFF, BORDER, 22));
        card.addView(text("选择车辆", 20, TEXT, true));
        TextView hint = text(vehicles.isEmpty() ? "以下为附近全部蓝牙设备" : "按信号强度排序", 12, MUTED);
        hint.setPadding(0, dp(4), 0, dp(10));
        card.addView(hint);

        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(list);
        int rowHeight = dp(62);
        int listHeight = Math.min(rowHeight * all.size() + dp(8), (int) (getResources().getDisplayMetrics().heightPixels * 0.5f));
        card.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, listHeight));

        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        boolean[] showingAll = {vehicles.isEmpty()};
        Runnable render = () -> {
            list.removeAllViews();
            List<ScanHit> source = showingAll[0] ? all : vehicles;
            for (ScanHit hit : source) {
                list.addView(createDeviceRow(hit, dialog));
            }
        };
        render.run();

        if (!vehicles.isEmpty() && all.size() > vehicles.size()) {
            TextView showAll = text("未找到车辆？显示全部蓝牙设备 ›", 12, ACCENT);
            showAll.setPadding(0, dp(10), 0, dp(4));
            showAll.setOnClickListener(view -> {
                showingAll[0] = true;
                hint.setText("以下为附近全部蓝牙设备");
                render.run();
                showAll.setVisibility(View.GONE);
            });
            card.addView(showAll);
        }
        Button cancel = button("取消", Style.SECONDARY);
        cancel.setOnClickListener(view -> dialog.dismiss());
        LinearLayout.LayoutParams cancelParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        cancelParams.topMargin = dp(8);
        card.addView(cancel, cancelParams);

        dialog.setContentView(card);
        dialog.setOnShowListener(ignored -> styleDialogWindow(dialog));
        dialog.show();
    }

    private View createDeviceRow(ScanHit hit, Dialog dialog) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(8), dp(12), dp(8));
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(58));
        rowParams.bottomMargin = dp(6);
        row.setBackground(rounded(CARD_SOFT, BORDER, 14));
        row.setClickable(true);
        row.setFocusable(true);
        row.setLayoutParams(rowParams);

        String model = VehicleModelCatalog.displayName(hit.advertisedName);
        String primary = model != null ? model : hit.advertisedName == null ? "未命名设备" : hit.advertisedName;
        TextView name = text(primary, 15, TEXT, true);
        row.addView(name);
        String serial = hit.advertisedName == null ? "" : hit.advertisedName + "  ·  ";
        row.addView(text(serial + hit.rssi + " dBm  ·  " + hit.shortAddress(), 11, MUTED));
        row.setOnClickListener(view -> {
            dialog.dismiss();
            connect(hit);
        });
        return row;
    }

    private void connect(ScanHit hit) {
        currentIdentity = null;
        authenticated = false;
        connected = true;
        selectedAddress = hit.device.getAddress();
        String model = VehicleModelCatalog.displayName(hit.advertisedName);
        deviceNameView.setText(model != null ? model
                : hit.advertisedName == null || hit.advertisedName.isEmpty() ? "九号车辆" : hit.advertisedName);
        deviceBaseMeta = hit.rssi + " dBm";
        deviceMetaView.setText((hit.advertisedName == null ? "" : hit.advertisedName + "  ·  ") + deviceBaseMeta);
        setStatus("正在连接 " + deviceNameView.getText() + "…");
        refreshControls();
        if (hit.isVehicleCandidate()) {
            reportModelAsync(hit);
        }
        client.connect(hit.device, hit.advertisedName);
    }

    // ------------------------------------------------------------ handshake

    private void confirmPairing() {
        if (currentIdentity == null) {
            setStatus("尚未读取到车辆身份");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("临时配对")
                .setMessage("配对会更新车辆保存的蓝牙密钥，请在 60 秒内按下车辆按键确认。新密钥将由 Android Keystore 加密保存在本机。")
                .setPositiveButton("开始配对", (dialog, which) -> executePairing())
                .setNegativeButton("取消", null)
                .show();
    }

    private void executePairing() {
        pairingInProgress = true;
        setStatus("正在准备配对…");
        refreshControls();
        client.pair(currentIdentity).whenComplete((key16, error) -> runOnUiThread(() -> {
            pairingInProgress = false;
            if (error != null) {
                setStatus("配对失败：" + safeMessage(error));
                refreshControls();
                return;
            }
            try {
                keyStore.save(selectedAddress, key16);
            } catch (Exception exception) {
                log("Pairing key save failed: " + safeMessage(exception));
            }
            setStatus("配对及认证成功，可以写入固件");
            refreshControls();
        }));
    }

    // -------------------------------------------------------------- firmware

    private void pickFirmware(FirmwareSlot slot) {
        if (isBusy()) {
            setStatus("已有操作正在执行，请稍候");
            return;
        }
        if (!authenticated) {
            setStatus("请先连接并认证车辆");
            return;
        }
        pickingSlot = slot;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            startActivityForResult(intent, REQUEST_PICK_FIRMWARE);
        } catch (Exception error) {
            setStatus("无法打开文件选择器：" + safeMessage(error));
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_PICK_FIRMWARE || resultCode != RESULT_OK
                || data == null || data.getData() == null || pickingSlot == null) {
            return;
        }
        FirmwareSlot slot = pickingSlot;
        pickingSlot = null;
        Uri uri = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) {
        }
        setStatus("正在读取 " + slot.board.tag + " 固件…");
        new Thread(() -> {
            try {
                String displayName = firmwareDisplayName(uri);
                byte[] firmware = readUriBytes(uri);
                if (firmware.length == 0) {
                    throw new SecurityException("固件文件为空");
                }
                if (slot.board == Board.MCU) {
                    if (displayName.toLowerCase(Locale.US).endsWith(".nb")) {
                        throw new SecurityException("这是配置 .nb 文件，请选择解压后的 MCU .bin 镜像");
                    }
                    String issue = McuIdentity.firmwareIssue(firmware);
                    if (issue != null) {
                        throw new SecurityException(issue);
                    }
                }
                String sha256 = toHex(MessageDigest.getInstance("SHA-256").digest(firmware));
                runOnUiThread(() -> {
                    slot.data = firmware;
                    slot.name = displayName;
                    slot.sha256 = sha256;
                    renderSlot(slot);
                    setStatus("已选择 " + displayName);
                    log("\n[" + slot.board.tag + " FW] name=" + displayName
                            + " size=" + firmware.length + " sha256=" + sha256);
                    refreshControls();
                });
            } catch (Exception error) {
                runOnUiThread(() -> setStatus("固件读取失败：" + safeMessage(error)));
            }
        }, "firmware-loader").start();
    }

    private void renderSlot(FirmwareSlot slot) {
        if (slot.data == null) {
            slot.fileNameView.setText("未选择固件");
            slot.fileMetaView.setText("点击选择 .bin 镜像");
            return;
        }
        slot.fileNameView.setText(slot.name);
        slot.fileNameView.setTextColor(TEXT);
        slot.fileMetaView.setText(String.format(Locale.US, "%,d B · sha256 %s…", slot.data.length, slot.sha256.substring(0, 16)));
    }

    private void confirmWrite(FirmwareSlot slot) {
        if (!authenticated) {
            setStatus("请先连接并认证车辆");
            return;
        }
        if (isBusy()) {
            setStatus("已有操作正在执行，请稍候");
            return;
        }
        if (slot.data == null) {
            setStatus("请先选择 " + slot.board.tag + " 固件");
            return;
        }
        StringBuilder message = new StringBuilder();
        message.append("目标：").append(slot.board.title);
        if (slot.board == Board.MCU) {
            message.append(String.format(Locale.US, " 0x%02X", mcuTargetAddress));
            message.append("\n方案：").append(mcuSchemeLabel(mcuScheme));
        }
        message.append("\n文件：").append(slot.name)
                .append("\n大小：").append(String.format(Locale.US, "%,d", slot.data.length)).append(" 字节")
                .append("\n\n写入期间保持车辆上电，不要锁车或断开蓝牙。");
        if (slot.board == Board.MCU) {
            message.append("\nMCU 刷坏无法通过蓝牙恢复，必须拆机重烧。");
        }
        new AlertDialog.Builder(this)
                .setTitle("确认写入 " + slot.board.tag + " 固件")
                .setMessage(message)
                .setPositiveButton("继续", (dialog, which) -> new AlertDialog.Builder(this)
                        .setTitle("二次确认")
                        .setMessage("即将向 " + slot.board.title + " 写入固件，再次确认继续。")
                        .setPositiveButton("确认写入", (second, whichSecond) -> startOta(slot))
                        .setNegativeButton("取消", null)
                        .show())
                .setNegativeButton("取消", null)
                .show();
    }

    private void startOta(FirmwareSlot slot) {
        otaInProgress = true;
        refreshControls();
        showProgress(slot);
        VehicleBleClient.OtaListener listener = new VehicleBleClient.OtaListener() {
            @Override
            public void onStage(String message) {
                runOnUiThread(() -> {
                    setStatus(message);
                    log("[" + slot.board.tag + " OTA] " + message);
                });
            }

            @Override
            public void onProgress(int percent, int packetIndex, int packetCount) {
                runOnUiThread(() -> {
                    updateProgress(slot.board.tag + " OTA", percent, packetIndex, packetCount);
                    setStatus(slot.board.tag + " OTA " + percent + "%");
                });
            }
        };
        CompletableFuture<Void> future;
        switch (slot.board) {
            case DIS:
                future = client.startDisOta(slot.data, listener);
                break;
            case TFT:
                future = client.startTftOta(slot.data, listener);
                break;
            default:
                future = client.startMcuOta(mcuTargetAddress, slot.data, mcuScheme, listener);
                break;
        }
        log("\n[" + slot.board.tag + " OTA] start target=" + (slot.board == Board.MCU
                ? String.format(Locale.US, "0x%02X", mcuTargetAddress) : slot.board.tag)
                + " size=" + slot.data.length);
        future.whenComplete((unused, error) -> runOnUiThread(() -> {
            otaInProgress = false;
            if (error == null) {
                finishProgress(true, slot.board == Board.MCU
                        ? "完成 · IAP CRC 已通过，MCU 正在重启"
                        : "完成 · 校验已通过，仪表正在重启");
                setStatus(slot.board.tag + " 固件写入完成");
                log("[" + slot.board.tag + " OTA] completed");
            } else {
                String detail = safeMessage(error);
                finishProgress(false, "失败 · " + detail);
                setStatus(slot.board.tag + " 写入失败：" + detail);
                log("[" + slot.board.tag + " OTA] failed: " + detail);
            }
            refreshControls();
        }));
    }

    private String mcuSchemeLabel(int scheme) {
        if (scheme == VehicleBleClient.MCU_MODE_MAXXIM) return "机械师2 · 128B 平铺";
        if (scheme == VehicleBleClient.MCU_MODE_N370C) return "N370C · 4096 分块";
        return "自动";
    }

    // ------------------------------------------------------------------ MCU

    private void probeMcuAddress() {
        if (!authenticated) {
            setStatus("请先连接并认证车辆");
            return;
        }
        if (isBusy()) {
            setStatus("已有操作正在执行，请稍候");
            return;
        }
        probeInProgress = true;
        refreshControls();
        setStatus("正在探测 MCU 地址（0x02 / 0x20 / 0x21）…");
        client.probeMcu().whenComplete((probe, error) -> runOnUiThread(() -> {
            probeInProgress = false;
            if (error != null) {
                setStatus("MCU 探测失败：" + safeMessage(error));
            } else if (probe == null) {
                setStatus("未发现 MCU，请确认车辆已上电、边撑收起后重试");
            } else {
                mcuTargetAddress = probe.boardId;
                String version = McuIdentity.formatVersion(probe.versionRaw);
                String pn = McuIdentity.decodePn(probe.pnRaw);
                mcuProbeInfo.setVisibility(View.VISIBLE);
                mcuProbeInfo.setText(String.format(Locale.US, "MCU 0x%02X · %s · 料号 %s", probe.boardId, version, pn));
                setStatus("已锁定 MCU 地址 " + String.format(Locale.US, "0x%02X", probe.boardId) + " · " + version);
                log("[MCU PROBE] addr=" + String.format(Locale.US, "0x%02X", probe.boardId)
                        + " version=" + version + " pn=" + pn);
            }
            refreshMcuSegments();
            refreshControls();
        }));
    }

    // ------------------------------------------------------------- progress

    private void showProgress(FirmwareSlot slot) {
        progressCard.setVisibility(View.VISIBLE);
        progressTitle.setText("正在写入 " + slot.board.title + " · " + slot.name);
        progressPercent.setText("0%");
        progressPercent.setTextColor(ACCENT);
        progressBar.setProgress(0);
        progressDetail.setText("准备写入 · 剩余时间计算中");
        otaStartedAtMs = SystemClock.elapsedRealtime();
        otaLastAtMs = 0;
        otaLastPacket = 0;
        otaSmoothedMsPerPacket = 0;
    }

    private void updateProgress(String channel, int percent, int packetIndex, int packetCount) {
        int bounded = Math.max(0, Math.min(100, percent));
        progressBar.setProgress(bounded);
        progressPercent.setText(bounded + "%");
        progressDetail.setText(channel + " · " + packetIndex + " / " + packetCount
                + " 块 · " + remainingTime(packetIndex, packetCount));
    }

    private String remainingTime(int packetIndex, int packetCount) {
        long now = SystemClock.elapsedRealtime();
        if (packetCount <= 0 || packetIndex >= packetCount) {
            return "预计剩余 00:00";
        }
        if (otaLastAtMs > 0 && packetIndex > otaLastPacket) {
            double sample = (now - otaLastAtMs) / (double) (packetIndex - otaLastPacket);
            otaSmoothedMsPerPacket = otaSmoothedMsPerPacket <= 0
                    ? sample : otaSmoothedMsPerPacket * 0.82 + sample * 0.18;
        }
        otaLastAtMs = now;
        otaLastPacket = packetIndex;
        double msPerPacket = otaSmoothedMsPerPacket;
        if (msPerPacket <= 0 && packetIndex >= 3) {
            msPerPacket = (now - otaStartedAtMs) / (double) packetIndex;
        }
        if (msPerPacket <= 0) return "预计剩余 计算中";
        long remainingMs = Math.max(0L, Math.round(msPerPacket * (packetCount - packetIndex)));
        long totalSeconds = Math.max(1L, (remainingMs + 999L) / 1000L);
        long hours = totalSeconds / 3600L;
        long minutes = totalSeconds % 3600L / 60L;
        long seconds = totalSeconds % 60L;
        return hours > 0
                ? String.format(Locale.US, "预计剩余 %d:%02d:%02d", hours, minutes, seconds)
                : String.format(Locale.US, "预计剩余 %02d:%02d", minutes, seconds);
    }

    private void finishProgress(boolean success, String detail) {
        if (success) {
            progressBar.setProgress(100);
            progressPercent.setText("100%");
            progressPercent.setTextColor(GREEN);
        }
        progressDetail.setText(detail);
        progressDetail.setTextColor(success ? TEXT_SOFT : ACCENT);
    }

    // -------------------------------------------------------------- callbacks

    @Override
    public void onStatus(String message) {
        runOnUiThread(() -> setStatus(message));
    }

    @Override
    public void onLog(String message) {
        runOnUiThread(() -> log(message));
    }

    @Override
    public void onIdentity(VehicleBleClient.Identity identity) {
        runOnUiThread(() -> {
            currentIdentity = identity;
            deviceMetaView.setText(deviceBaseMeta);
            log("\nVehicle identity serial=" + client.maskedSerial()
                    + " saved_key_on_vehicle=" + identity.savedKey);
            if (pairingInProgress) return;
            byte[] savedKey = identity.savedKey ? keyStore.load(selectedAddress) : null;
            if (savedKey != null) {
                setStatus("正在使用本机保存的密钥认证…");
                client.login(identity, savedKey).whenComplete((unused, error) -> runOnUiThread(() -> {
                    if (error != null && client.isAuthenticated()) {
                        setStatus("已保存密钥认证失败，请重新临时配对");
                        refreshControls();
                    }
                }));
                return;
            }
            setStatus(identity.savedKey
                    ? "车辆已有蓝牙密码，本机没有对应密钥，请临时配对"
                    : "车辆尚未保存蓝牙密码，请临时配对");
            refreshControls();
        });
    }

    @Override
    public void onAuthenticated() {
        runOnUiThread(() -> {
            pairingInProgress = false;
            setStatus("车辆认证成功，可以写入固件");
            log("\nAUTHENTICATION OK · DIS / TFT / MCU READY");
            refreshControls();
        });
    }

    @Override
    public void onDisconnected(String reason) {
        runOnUiThread(() -> {
            connected = false;
            otaInProgress = false;
            probeInProgress = false;
            pairingInProgress = false;
            currentIdentity = null;
            deviceBaseMeta = "点击「扫描车辆」开始";
            deviceNameView.setText("未连接车辆");
            deviceMetaView.setText(deviceBaseMeta);
            setStatus(reason);
            refreshControls();
        });
    }

    // ------------------------------------------------------------------ state

    private boolean isBusy() {
        return otaInProgress || probeInProgress || pairingInProgress || client.isOtaInProgress();
    }

    private void setStatus(String message) {
        statusText.setText(message);
    }

    private void refreshControls() {
        authenticated = client != null && client.isAuthenticated();
        boolean busy = isBusy();

        if (authenticated) {
            connectionPill.setText("已认证");
            connectionPill.setTextColor(GREEN);
            connectionPill.setBackground(rounded(GREEN_TINT, 0xFFB5E3CB, 99));
            statusDot.setTextColor(GREEN);
        } else if (connected) {
            connectionPill.setText("已连接");
            connectionPill.setTextColor(ACCENT);
            connectionPill.setBackground(rounded(ACCENT_TINT, ACCENT_BORDER, 99));
            statusDot.setTextColor(ACCENT);
        } else {
            connectionPill.setText("未连接");
            connectionPill.setTextColor(MUTED);
            connectionPill.setBackground(rounded(CARD_SOFT, BORDER, 99));
            statusDot.setTextColor(MUTED);
        }

        scanIndicator.setVisibility(scanning ? View.VISIBLE : View.GONE);
        scanButton.setText(scanning ? "扫描中…" : "扫描车辆");
        scanButton.setEnabled(!scanning && !busy);
        disconnectButton.setEnabled(connected && !busy);
        disconnectButton.setVisibility(connected ? View.VISIBLE : View.GONE);

        boolean needPair = connected && currentIdentity != null && !authenticated && !pairingInProgress;
        pairButton.setVisibility(needPair ? View.VISIBLE : View.GONE);
        pairButton.setEnabled(!busy);

        for (FirmwareSlot slot : slots) {
            boolean ready = authenticated && !busy;
            slot.card.setAlpha(ready || authenticated ? 1f : 0.55f);
            slot.selectButton.setEnabled(ready);
            slot.writeButton.setEnabled(ready && slot.data != null);
        }
        if (!mcuAddressSegments.isEmpty()) refreshMcuSegments();
    }

    private void log(String message) {
        if (logView == null) return;
        logView.append((logView.length() == 0 ? "" : "\n") + message);
        if (logView.length() > LOG_CHAR_LIMIT) {
            logView.setText("…" + logView.getText().subSequence(logView.length() - LOG_CHAR_LIMIT / 2, logView.length()));
        }
    }

    // ------------------------------------------------------------------ utils

    private boolean hasPermissions() {
        for (String permission : requiredPermissions()) {
            if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return true;
    }

    private static String[] requiredPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            return new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT};
        }
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_PERMISSIONS) {
            if (hasPermissions()) {
                startScan();
            } else {
                setStatus("未授予蓝牙扫描/连接权限");
            }
        }
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (scanning && adapter != null) {
            try {
                adapter.getBluetoothLeScanner().stopScan(scanCallback);
            } catch (Exception ignored) {
            }
        }
        client.close();
        super.onDestroy();
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            BluetoothDevice device = result.getDevice();
            String name = result.getScanRecord() == null ? null : result.getScanRecord().getDeviceName();
            if (name == null || name.trim().isEmpty()) {
                try {
                    name = device.getName();
                } catch (SecurityException ignored) {
                }
            }
            scanHits.put(device.getAddress(), new ScanHit(device, name == null ? null : name.trim(), result.getRssi()));
        }

        @Override
        public void onBatchScanResults(List<ScanResult> results) {
            for (ScanResult result : results) {
                onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, result);
            }
        }

        @Override
        public void onScanFailed(int errorCode) {
            runOnUiThread(() -> {
                if (!scanning) return;
                handler.removeCallbacks(finishScanRunnable);
                scanning = false;
                setStatus("蓝牙扫描启动失败，错误码 " + errorCode);
                refreshControls();
            });
        }
    };

    private String firmwareDisplayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(
                uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) {
                    String value = cursor.getString(index);
                    if (value != null && !value.isEmpty()) {
                        return value;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        String fallback = uri.getLastPathSegment();
        return fallback == null ? "firmware.bin" : fallback;
    }

    private byte[] readUriBytes(Uri uri) throws IOException {
        try (InputStream input = getContentResolver().openInputStream(uri)) {
            if (input == null) {
                throw new IOException("无法打开所选文件");
            }
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                if (read == 0) continue;
                output.write(buffer, 0, read);
            }
            return output.toByteArray();
        }
    }

    private static String toHex(byte[] data) {
        StringBuilder builder = new StringBuilder(data.length * 2);
        for (byte value : data) {
            builder.append(String.format(Locale.US, "%02x", value & 0xFF));
        }
        return builder.toString();
    }

    private static String safeMessage(Throwable throwable) {
        Throwable value = throwable;
        while (value.getCause() != null) {
            value = value.getCause();
        }
        return value.getMessage() == null ? value.getClass().getSimpleName() : value.getMessage();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static final class FirmwareSlot {
        final Board board;
        View card;
        TextView fileNameView;
        TextView fileMetaView;
        Button selectButton;
        Button writeButton;
        byte[] data;
        String name = "";
        String sha256 = "";

        FirmwareSlot(Board board) {
            this.board = board;
        }
    }

    private static final class ScanHit {
        final BluetoothDevice device;
        final String advertisedName;
        final int rssi;

        ScanHit(BluetoothDevice device, String advertisedName, int rssi) {
            this.device = device;
            this.advertisedName = advertisedName;
            this.rssi = rssi;
        }

        String shortAddress() {
            String address = device.getAddress();
            if (address == null || address.length() < 5) return "****";
            return "****" + address.substring(address.length() - 5);
        }

        boolean isVehicleCandidate() {
            if (advertisedName == null || advertisedName.startsWith("NBNavi")) return false;
            return VehicleModelCatalog.isKnownSerial(advertisedName) || advertisedName.matches("^[A-Z0-9]{14}$");
        }
    }
}
