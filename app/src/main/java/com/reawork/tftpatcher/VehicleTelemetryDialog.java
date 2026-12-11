package com.reawork.tftpatcher;

import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Full-screen read-only telemetry monitor and structured JSONL session recorder.
 * Strictly sends CMD_READ (0x01) requests only and never modifies vehicle state.
 */
final class VehicleTelemetryDialog extends Dialog {
    interface Actions {
        CompletableFuture<List<VehicleTelemetryProtocol.RegisterReadResult>> readBlocks(
                List<VehicleTelemetryProtocol.ReadBlock> blocks,
                int timeoutMs,
                boolean fallbackToSingle,
                boolean skipSilentSecondaryBoards,
                AtomicBoolean cancelled,
                VehicleBleClient.TelemetryBatchListener listener
        );

        int getSessionCounter();

        void requestExportLog(TelemetrySessionLogger logger);
    }

    private final Actions actions;
    private final TelemetrySessionLogger logger;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final PowerDiagnosticPoller<CycleResult> poller;

    private final TextView statusView;
    private final TextView timingView;
    private final TextView speedValueView;
    private final TextView powerValueView;
    private final TextView calcPowerView;
    private final TextView batteryDetailView;
    private final TextView tripDetailView;
    private final TextView secondaryDetailView;
    private final TextView statsView;
    private final TextView rawDetailView;
    private final TextView pollButton;
    private final TextView dumpButton;
    private final TextView exportButton;
    private final TextView copyButton;
    private final EditText customMarkerInput;

    private final Map<Integer, VehicleTelemetryProtocol.DecodedRegister> latestDisRegs = new LinkedHashMap<>();
    private final Map<Integer, Map<Integer, VehicleTelemetryProtocol.DecodedRegister>> secondaryRegs = new LinkedHashMap<>();
    private final Set<Integer> liveSecondaryBoards = new LinkedHashSet<>();

    private AtomicBoolean activeCancel;
    private boolean dumpInProgress;
    private boolean resumePollAfterDump;
    private boolean dismissed;
    private boolean disconnected;
    private long lastSuccessAt;
    private String lastSuccessWall = "尚无回执";

    private static final class CycleResult {
        final Map<Integer, VehicleTelemetryProtocol.DecodedRegister> disRegs;
        final Map<Integer, Map<Integer, VehicleTelemetryProtocol.DecodedRegister>> extraBoardRegs;
        final int okCount;
        final int totalCount;
        final long cycleMs;

        CycleResult(
                Map<Integer, VehicleTelemetryProtocol.DecodedRegister> disRegs,
                Map<Integer, Map<Integer, VehicleTelemetryProtocol.DecodedRegister>> extraBoardRegs,
                int okCount,
                int totalCount,
                long cycleMs
        ) {
            this.disRegs = disRegs;
            this.extraBoardRegs = extraBoardRegs;
            this.okCount = okCount;
            this.totalCount = totalCount;
            this.cycleMs = cycleMs;
        }
    }

    private final Runnable ageRefresh = new Runnable() {
        @Override
        public void run() {
            if (dismissed) {
                return;
            }
            renderTiming();
            handler.postDelayed(this, 500L);
        }
    };

    VehicleTelemetryDialog(
            Context context,
            String vehicleLabel,
            TelemetrySessionLogger logger,
            Actions actions
    ) {
        super(context);
        this.logger = logger;
        this.actions = actions;
        requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout root = AppUi.column(context);
        root.setPadding(dp(18), dp(10), dp(18), dp(16));
        root.setBackgroundColor(AppUi.BG);

        LinearLayout titleRow = new LinearLayout(context);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        UiIconView back = new UiIconView(context, "back", AppUi.TEXT);
        back.setContentDescription("返回车辆页面");
        back.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        back.setOnClickListener(v -> dismiss());
        titleRow.addView(back, new LinearLayout.LayoutParams(dp(44), dp(48)));
        LinearLayout titleCol = AppUi.column(context);
        TextView title = AppUi.text(context, "实时车况与日志", 20, AppUi.TEXT);
        title.setTypeface(null, Typeface.BOLD);
        TextView subTitle = AppUi.text(
                context,
                vehicleLabel + " · 只读模式（CMD_READ，不写车机）",
                11,
                AppUi.MUTED
        );
        subTitle.setPadding(0, dp(2), 0, 0);
        titleCol.addView(title);
        titleCol.addView(subTitle);
        titleCol.setPadding(dp(6), 0, 0, 0);
        titleRow.addView(titleCol, new LinearLayout.LayoutParams(0, -2, 1));
        root.addView(titleRow);

        ScrollView scroll = new ScrollView(context);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout body = AppUi.column(context);
        body.setPadding(0, dp(12), 0, dp(18));

        // Status banner
        LinearLayout statusCard = AppUi.card(context);
        statusCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        statusView = AppUi.text(context, "就绪：点击下方开始实时轮询，或先执行一次全量快照扫描。", 13, AppUi.TEXT);
        timingView = AppUi.text(context, "日志已自动创建：" + logger.getLogFile().getName(), 11, AppUi.MUTED);
        timingView.setPadding(0, dp(6), 0, 0);
        statusCard.addView(statusView);
        statusCard.addView(timingView);
        body.addView(statusCard);
        body.addView(AppUi.space(context, 12));

        // Hero Speed + Power Row
        LinearLayout heroRow = new LinearLayout(context);
        heroRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout speedCard = AppUi.card(context);
        speedCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        speedCard.addView(AppUi.text(context, "实时车速 DIS[0xB6]", 11, AppUi.MUTED));
        speedValueView = AppUi.text(context, "—", 24, AppUi.ACCENT);
        speedValueView.setTypeface(null, Typeface.BOLD);
        speedValueView.setPadding(0, dp(8), 0, 0);
        speedCard.addView(speedValueView);
        LinearLayout.LayoutParams halfLeft = new LinearLayout.LayoutParams(0, -2, 1);
        halfLeft.rightMargin = dp(6);
        heroRow.addView(speedCard, halfLeft);

        LinearLayout powerCard = AppUi.card(context);
        powerCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        powerCard.addView(AppUi.text(context, "实时功率 DIS[0xBD]", 11, AppUi.MUTED));
        powerValueView = AppUi.text(context, "—", 24, AppUi.TEXT);
        powerValueView.setTypeface(null, Typeface.BOLD);
        powerValueView.setPadding(0, dp(8), 0, 0);
        calcPowerView = AppUi.text(context, "U×I 估算：—", 11, AppUi.MUTED);
        calcPowerView.setPadding(0, dp(4), 0, 0);
        powerCard.addView(powerValueView);
        powerCard.addView(calcPowerView);
        LinearLayout.LayoutParams halfRight = new LinearLayout.LayoutParams(0, -2, 1);
        halfRight.leftMargin = dp(6);
        heroRow.addView(powerCard, halfRight);
        body.addView(heroRow);
        body.addView(AppUi.space(context, 12));

        // Battery card
        LinearLayout batteryCard = AppUi.card(context);
        batteryCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        TextView batTitle = AppUi.text(context, "电池电压 / 电流 / 温度 / 电量", 13, AppUi.TEXT);
        batTitle.setTypeface(null, Typeface.BOLD);
        batteryDetailView = monoText(context, "等待读取…");
        batteryDetailView.setPadding(0, dp(8), 0, 0);
        batteryCard.addView(batTitle);
        batteryCard.addView(batteryDetailView);
        body.addView(batteryCard);
        body.addView(AppUi.space(context, 12));

        // Trip & Range card
        LinearLayout tripCard = AppUi.card(context);
        tripCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        TextView tripTitle = AppUi.text(context, "里程 / 续航 / 能耗", 13, AppUi.TEXT);
        tripTitle.setTypeface(null, Typeface.BOLD);
        tripDetailView = monoText(context, "等待读取…");
        tripDetailView.setPadding(0, dp(8), 0, 0);
        tripCard.addView(tripTitle);
        tripCard.addView(tripDetailView);
        body.addView(tripCard);
        body.addView(AppUi.space(context, 12));

        // Secondary boards (ESC / BMS1 / BMS2 / ECU / TFT) card
        LinearLayout secondaryCard = AppUi.card(context);
        secondaryCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        TextView secTitle = AppUi.text(context, "扩展控制器探测（电控 ESC / BMS / ECU）", 13, AppUi.TEXT);
        secTitle.setTypeface(null, Typeface.BOLD);
        secondaryDetailView = monoText(context, "点击下方「全量扫描快照」自动探测电控 0x20 / 电池 0x22 / 0x24 / 云盒 0x16 及其全部寄存器。");
        secondaryDetailView.setPadding(0, dp(8), 0, 0);
        secondaryCard.addView(secTitle);
        secondaryCard.addView(secondaryDetailView);
        body.addView(secondaryCard);
        body.addView(AppUi.space(context, 12));

        // Scene markers card
        LinearLayout markerCard = AppUi.card(context);
        markerCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        TextView markerTitle = AppUi.text(context, "场景打标（方便后续对照分析日志）", 13, AppUi.TEXT);
        markerTitle.setTypeface(null, Typeface.BOLD);
        TextView markerHint = AppUi.text(
                context,
                "切换动作时点一下标签，日志会打入精确时间戳标记；再结合全量扫描即可定位每个寄存器含义。",
                11,
                AppUi.MUTED
        );
        markerHint.setPadding(0, dp(4), 0, dp(10));
        markerCard.addView(markerTitle);
        markerCard.addView(markerHint);
        markerCard.addView(buildMarkerRow(context, new String[]{"静止上电", "空转拧把", "低速骑行"}));
        markerCard.addView(AppUi.space(context, 8));
        markerCard.addView(buildMarkerRow(context, new String[]{"急加速", "滑行回充", "充电中"}));
        markerCard.addView(AppUi.space(context, 10));

        LinearLayout customRow = new LinearLayout(context);
        customRow.setGravity(Gravity.CENTER_VERTICAL);
        customMarkerInput = new EditText(context);
        customMarkerInput.setHint("自定义备注（如：表显 32km/h、满电 54.6V）");
        AppUi.input(customMarkerInput);
        customMarkerInput.setTextSize(13);
        TextView addMarkerBtn = AppUi.button(context, "记录", false);
        addMarkerBtn.setMinHeight(dp(44));
        addMarkerBtn.setMinimumHeight(dp(44));
        addMarkerBtn.setOnClickListener(v -> {
            String note = customMarkerInput.getText().toString().trim();
            if (note.isEmpty()) {
                Toast.makeText(getContext(), "请先输入备注内容", Toast.LENGTH_SHORT).show();
                return;
            }
            recordMarker("自定义备注", note);
            customMarkerInput.setText("");
        });
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(0, -2, 1);
        inputLp.rightMargin = dp(8);
        customRow.addView(customMarkerInput, inputLp);
        customRow.addView(addMarkerBtn, new LinearLayout.LayoutParams(-2, -2));
        markerCard.addView(customRow);
        body.addView(markerCard);
        body.addView(AppUi.space(context, 12));

        // Log stats & expandable raw register view
        LinearLayout logCard = AppUi.card(context);
        logCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        TextView logTitle = AppUi.text(context, "采集统计与原始寄存器", 13, AppUi.TEXT);
        logTitle.setTypeface(null, Typeface.BOLD);
        statsView = monoText(context, "统计初始化中…");
        statsView.setPadding(0, dp(8), 0, dp(10));
        logCard.addView(logTitle);
        logCard.addView(statsView);

        LinearLayout rawContainer = AppUi.column(context);
        rawContainer.setVisibility(View.GONE);
        rawDetailView = monoText(context, "暂无原始数据");
        rawDetailView.setPadding(0, dp(10), 0, 0);
        rawContainer.addView(rawDetailView);

        TextView toggleRawBtn = AppUi.button(context, "展开原始寄存器 HEX 与日志事件", false);
        toggleRawBtn.setOnClickListener(v -> {
            boolean open = AppMotion.toggleExpansion(rawContainer);
            toggleRawBtn.setText(open ? "收起原始寄存器 HEX" : "展开原始寄存器 HEX 与日志事件");
        });
        logCard.addView(toggleRawBtn, new LinearLayout.LayoutParams(-1, -2));
        logCard.addView(rawContainer);
        body.addView(logCard);

        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        // Bottom action bar
        LinearLayout actionsBar = AppUi.column(context);
        actionsBar.setPadding(0, dp(8), 0, 0);

        LinearLayout row1 = new LinearLayout(context);
        pollButton = AppUi.button(context, "开始实时轮询", true);
        dumpButton = AppUi.button(context, "全量扫描快照", false);
        LinearLayout.LayoutParams r1Left = new LinearLayout.LayoutParams(0, dp(48), 1);
        r1Left.rightMargin = dp(6);
        LinearLayout.LayoutParams r1Right = new LinearLayout.LayoutParams(0, dp(48), 1);
        r1Right.leftMargin = dp(6);
        row1.addView(pollButton, r1Left);
        row1.addView(dumpButton, r1Right);
        actionsBar.addView(row1);
        actionsBar.addView(AppUi.space(context, 8));

        LinearLayout row2 = new LinearLayout(context);
        exportButton = AppUi.button(context, "导出完整 JSONL 日志", false);
        copyButton = AppUi.button(context, "复制日志摘要", false);
        LinearLayout.LayoutParams r2Left = new LinearLayout.LayoutParams(0, dp(48), 1);
        r2Left.rightMargin = dp(6);
        LinearLayout.LayoutParams r2Right = new LinearLayout.LayoutParams(0, dp(48), 1);
        r2Right.leftMargin = dp(6);
        row2.addView(exportButton, r2Left);
        row2.addView(copyButton, r2Right);
        actionsBar.addView(row2);

        root.addView(actionsBar);
        setContentView(root);
        setCanceledOnTouchOutside(false);

        poller = new PowerDiagnosticPoller<>(
                (action, delay) -> {
                    handler.postDelayed(action, delay);
                    return () -> handler.removeCallbacks(action);
                },
                this::executeLiveCycle,
                new PowerDiagnosticPoller.Listener<CycleResult>() {
                    @Override
                    public void onSample(CycleResult sample) {
                        onLiveSample(sample);
                    }

                    @Override
                    public void onError(Throwable error) {
                        onLiveError(error);
                    }

                    @Override
                    public void onRunningChanged(boolean running) {
                        updateControls();
                        if (running) {
                            logger.logEvent("poll_start", "开始实时只读轮询");
                            statusView.setText("实时轮询中（约 1Hz，只读模式）…");
                        } else if (!dumpInProgress && !disconnected) {
                            logger.logEvent("poll_pause", "暂停实时轮询");
                            statusView.setText("实时轮询已暂停");
                        }
                        renderStats();
                    }
                }
        );

        pollButton.setOnClickListener(v -> {
            if (disconnected || dumpInProgress) {
                return;
            }
            if (poller.isRunning()) {
                poller.pause();
            } else {
                poller.start();
            }
        });
        dumpButton.setOnClickListener(v -> {
            if (disconnected) {
                return;
            }
            if (dumpInProgress) {
                cancelActiveScan();
            } else {
                startFullDump();
            }
        });
        exportButton.setOnClickListener(v -> actions.requestExportLog(logger));
        copyButton.setOnClickListener(v -> copySummaryToClipboard());

        renderStats();
        updateControls();
    }

    @Override
    public void show() {
        Window window = getWindow();
        if (window != null) {
            window.setWindowAnimations(R.style.AppPageDialogAnimation);
        }
        super.show();
        window = getWindow();
        if (window != null) {
            window.setBackgroundDrawableResource(android.R.color.transparent);
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            window.setStatusBarColor(AppUi.BG);
            window.setNavigationBarColor(AppUi.BG);
        }
        handler.post(ageRefresh);
        poller.start();
    }

    @Override
    public void dismiss() {
        if (!dismissed) {
            dismissed = true;
            cancelActiveScan();
            poller.close();
            handler.removeCallbacksAndMessages(null);
            logger.logEvent("dialog_closed", "关闭实时监控页");
            logger.close();
        }
        super.dismiss();
    }

    void connectionStopped(String reason) {
        if (dismissed) {
            return;
        }
        disconnected = true;
        cancelActiveScan();
        poller.pause();
        logger.logEvent("disconnected", reason);
        statusView.setText("蓝牙已断开：" + reason + "（仍可导出或复制已采集日志）");
        updateControls();
        renderStats();
    }

    void notifyExportResult(boolean success, String message) {
        if (dismissed) {
            return;
        }
        logger.logEvent(success ? "export_ok" : "export_fail", message);
        statusView.setText(message);
        renderStats();
    }

    private CompletableFuture<CycleResult> executeLiveCycle() {
        final long cycleStartMs = SystemClock.elapsedRealtime();
        final AtomicBoolean cancelToken = new AtomicBoolean(false);
        activeCancel = cancelToken;

        List<VehicleTelemetryProtocol.ReadBlock> blocks = new ArrayList<>(VehicleTelemetryProtocol.LIVE_DIS_BLOCKS);
        // If secondary ESC or BMS1 was discovered responding during full dump, include compact live read!
        if (liveSecondaryBoards.contains(VehicleTelemetryProtocol.BOARD_BMS1)) {
            blocks.add(new VehicleTelemetryProtocol.ReadBlock(
                    VehicleTelemetryProtocol.BOARD_BMS1, 0x30, 16, "BMS1_LIVE_30_37",
                    new int[]{2, 2, 2, 2, 2, 2, 2, 2}
            ));
        }
        if (liveSecondaryBoards.contains(VehicleTelemetryProtocol.BOARD_ESC)) {
            blocks.add(new VehicleTelemetryProtocol.ReadBlock(
                    VehicleTelemetryProtocol.BOARD_ESC, 0xB0, 16, "ESC_LIVE_B0_B7",
                    new int[]{2, 2, 2, 2, 2, 2, 2, 2}
            ));
        }

        final Map<Integer, VehicleTelemetryProtocol.DecodedRegister> cycleDis = new LinkedHashMap<>();
        final Map<Integer, Map<Integer, VehicleTelemetryProtocol.DecodedRegister>> cycleExtra = new LinkedHashMap<>();
        final int[] counters = new int[2]; // [0]=ok, [1]=total

        return actions.readBlocks(
                blocks,
                1200,
                true,
                false,
                cancelToken,
                new VehicleBleClient.TelemetryBatchListener() {
                    @Override
                    public void onBlockResult(
                            VehicleTelemetryProtocol.ReadBlock block,
                            VehicleTelemetryProtocol.RegisterReadResult result,
                            int completedSteps,
                            int totalSteps
                    ) {
                        logger.logRegisterRead("live", result);
                        counters[1]++;
                        if (result.isSuccess()) {
                            counters[0]++;
                            List<VehicleTelemetryProtocol.DecodedRegister> unpacked =
                                    VehicleTelemetryProtocol.unpackBlock(block, result.payload);
                            if (block.boardId == VehicleTelemetryProtocol.BOARD_DIS) {
                                for (VehicleTelemetryProtocol.DecodedRegister d : unpacked) {
                                    cycleDis.put(d.reg, d);
                                }
                            } else {
                                Map<Integer, VehicleTelemetryProtocol.DecodedRegister> bMap =
                                        cycleExtra.computeIfAbsent(block.boardId, k -> new LinkedHashMap<>());
                                for (VehicleTelemetryProtocol.DecodedRegister d : unpacked) {
                                    bMap.put(d.reg, d);
                                }
                            }
                        }
                    }

                    @Override
                    public void onUnmatchedFrame(int replyCounter, byte[] plainFrame) {
                        logger.logUnmatchedFrame(replyCounter, plainFrame);
                    }
                }
        ).thenApply(results -> {
            long elapsed = Math.max(0L, SystemClock.elapsedRealtime() - cycleStartMs);
            if (counters[0] == 0) {
                throw new IllegalStateException("本轮所有寄存器读取均超时或无应答");
            }
            logger.logLiveCycle(cycleDis, elapsed);
            return new CycleResult(cycleDis, cycleExtra, counters[0], counters[1], elapsed);
        });
    }

    private void onLiveSample(CycleResult sample) {
        if (dismissed) {
            return;
        }
        latestDisRegs.putAll(sample.disRegs);
        for (Map.Entry<Integer, Map<Integer, VehicleTelemetryProtocol.DecodedRegister>> entry
                : sample.extraBoardRegs.entrySet()) {
            secondaryRegs.computeIfAbsent(entry.getKey(), k -> new LinkedHashMap<>())
                    .putAll(entry.getValue());
        }
        lastSuccessAt = SystemClock.elapsedRealtime();
        lastSuccessWall = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date());
        statusView.setText(String.format(
                Locale.US,
                "实时更新成功 · %d/%d 块响应 · 耗时 %d ms",
                sample.okCount,
                sample.totalCount,
                sample.cycleMs
        ));
        renderTelemetry();
        renderStats();
        renderTiming();
    }

    private void onLiveError(Throwable error) {
        if (dismissed) {
            return;
        }
        Throwable cause = error;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        String msg = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
        statusView.setText("读取失败（将自动重试）：" + msg);
        renderStats();
        renderTiming();
    }

    private void startFullDump() {
        if (dumpInProgress || disconnected) {
            return;
        }
        resumePollAfterDump = poller.isRunning();
        if (resumePollAfterDump) {
            poller.pause();
        }
        dumpInProgress = true;
        updateControls();
        statusView.setText("等待当前轮询排空，准备全量快照扫描…");
        poller.whenIdle().whenComplete((ignored, err) -> handler.post(() -> {
            if (dismissed || disconnected || !dumpInProgress) {
                dumpInProgress = false;
                updateControls();
                return;
            }
            executeFullDumpNow();
        }));
    }

    private void executeFullDumpNow() {
        final long startMs = SystemClock.elapsedRealtime();
        final AtomicBoolean cancelToken = new AtomicBoolean(false);
        activeCancel = cancelToken;

        List<VehicleTelemetryProtocol.ReadBlock> allBlocks = new ArrayList<>();
        allBlocks.addAll(VehicleTelemetryProtocol.FULL_DIS_DUMP_BLOCKS);
        allBlocks.addAll(VehicleTelemetryProtocol.SECONDARY_BOARD_PROBES);

        logger.logFullDumpStart("用户触发全量快照（DIS 178项 + 5个扩展板探测）");
        statusView.setText("正在全量扫描 0/" + allBlocks.size() + " …");

        final int[] regCounters = new int[2]; // [0]=totalRegs, [1]=nonZero
        final Set<Integer> boardsHit = new LinkedHashSet<>();

        actions.readBlocks(
                allBlocks,
                650,
                true,
                true,
                cancelToken,
                new VehicleBleClient.TelemetryBatchListener() {
                    @Override
                    public void onBlockResult(
                            VehicleTelemetryProtocol.ReadBlock block,
                            VehicleTelemetryProtocol.RegisterReadResult result,
                            int completedSteps,
                            int totalSteps
                    ) {
                        String phase = block.boardId == VehicleTelemetryProtocol.BOARD_DIS ? "dump_dis" : "probe";
                        logger.logRegisterRead(phase, result);
                        if (result.isSuccess()) {
                            boardsHit.add(block.boardId & 0xFF);
                            List<VehicleTelemetryProtocol.DecodedRegister> unpacked =
                                    VehicleTelemetryProtocol.unpackBlock(block, result.payload);
                            for (VehicleTelemetryProtocol.DecodedRegister d : unpacked) {
                                regCounters[0]++;
                                if (hasNonZeroByte(d.rawBytes)) {
                                    regCounters[1]++;
                                }
                                logger.logFullDumpRegister(block.boardId, d);
                            }
                            handler.post(() -> {
                                if (dismissed) return;
                                if (block.boardId == VehicleTelemetryProtocol.BOARD_DIS) {
                                    for (VehicleTelemetryProtocol.DecodedRegister d : unpacked) {
                                        latestDisRegs.put(d.reg, d);
                                    }
                                } else {
                                    secondaryRegs.computeIfAbsent(block.boardId, k -> new LinkedHashMap<>())
                                            .putAll(toMap(unpacked));
                                    if (block.boardId == VehicleTelemetryProtocol.BOARD_BMS1
                                            || block.boardId == VehicleTelemetryProtocol.BOARD_ESC) {
                                        liveSecondaryBoards.add(block.boardId);
                                    }
                                }
                            });
                        }
                        handler.post(() -> {
                            if (dismissed || !dumpInProgress) return;
                            statusView.setText(String.format(
                                    Locale.US,
                                    "正在全量扫描 %d/%d · 当前 %s[0x%02X] · 已捕获 %d 项",
                                    completedSteps,
                                    totalSteps,
                                    VehicleTelemetryProtocol.boardName(block.boardId),
                                    block.startReg,
                                    regCounters[0]
                            ));
                        });
                    }

                    @Override
                    public void onUnmatchedFrame(int replyCounter, byte[] plainFrame) {
                        logger.logUnmatchedFrame(replyCounter, plainFrame);
                    }
                }
        ).whenComplete((results, error) -> handler.post(() -> {
            long durationMs = Math.max(0L, SystemClock.elapsedRealtime() - startMs);
            dumpInProgress = false;
            List<Integer> respondedList = new ArrayList<>(boardsHit);
            logger.logFullDumpEnd(regCounters[0], regCounters[1], respondedList, durationMs);
            if (dismissed) {
                return;
            }
            if (error != null) {
                Throwable cause = error;
                while (cause.getCause() != null) cause = cause.getCause();
                statusView.setText("全量扫描中断：" + cause.getMessage());
            } else if (cancelToken.get()) {
                statusView.setText(String.format(
                        Locale.US,
                        "全量扫描已手动取消（已记录 %d 项寄存器）",
                        regCounters[0]
                ));
            } else {
                lastSuccessAt = SystemClock.elapsedRealtime();
                lastSuccessWall = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date());
                statusView.setText(String.format(
                        Locale.US,
                        "全量扫描完成：捕获 %d 项（非零 %d），耗时 %.1fs",
                        regCounters[0],
                        regCounters[1],
                        durationMs / 1000.0
                ));
            }
            renderTelemetry();
            renderStats();
            updateControls();
            if (resumePollAfterDump && !disconnected && !cancelToken.get()) {
                poller.start();
            }
        }));
    }

    private void cancelActiveScan() {
        AtomicBoolean token = activeCancel;
        if (token != null) {
            token.set(true);
        }
    }

    private void recordMarker(String tag, String note) {
        logger.logMarker(tag, note);
        statusView.setText("已打标：" + tag + (note != null && !note.isEmpty() ? " (" + note + ")" : ""));
        renderStats();
        Toast.makeText(getContext(), "已写入日志标记：" + tag, Toast.LENGTH_SHORT).show();
    }

    private void copySummaryToClipboard() {
        String text = logger.buildSummaryText();
        ClipboardManager cm = (ClipboardManager) getContext().getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("NinebotDebug Telemetry Summary", text));
            Toast.makeText(getContext(), "已复制日志摘要到剪贴板", Toast.LENGTH_SHORT).show();
        }
    }

    private void renderTelemetry() {
        VehicleTelemetryProtocol.DecodedRegister rSpeed = latestDisRegs.get(0xB6);
        VehicleTelemetryProtocol.DecodedRegister rPower = latestDisRegs.get(0xBD);
        VehicleTelemetryProtocol.DecodedRegister rBmsVolt = latestDisRegs.get(0x33);
        VehicleTelemetryProtocol.DecodedRegister rBmsCurr = latestDisRegs.get(0x34);
        VehicleTelemetryProtocol.DecodedRegister rBmsTemp = latestDisRegs.get(0x35);
        VehicleTelemetryProtocol.DecodedRegister rSysVolt = latestDisRegs.get(0xB1);
        VehicleTelemetryProtocol.DecodedRegister rDrvVolt = latestDisRegs.get(0x3C);
        VehicleTelemetryProtocol.DecodedRegister rSysCurr = latestDisRegs.get(0x3E);
        VehicleTelemetryProtocol.DecodedRegister rSocTotal = latestDisRegs.get(0xB5);
        VehicleTelemetryProtocol.DecodedRegister rLi12 = latestDisRegs.get(0xB3);
        VehicleTelemetryProtocol.DecodedRegister rLi34 = latestDisRegs.get(0xB4);
        VehicleTelemetryProtocol.DecodedRegister rBmsStatus = latestDisRegs.get(0x30);
        VehicleTelemetryProtocol.DecodedRegister rBmsCap = latestDisRegs.get(0x31);
        VehicleTelemetryProtocol.DecodedRegister rBmsSoc = latestDisRegs.get(0x32);
        VehicleTelemetryProtocol.DecodedRegister r18650Soc = latestDisRegs.get(0x4A);
        VehicleTelemetryProtocol.DecodedRegister r18650Volt = latestDisRegs.get(0x4B);

        speedValueView.setText(VehicleTelemetryProtocol.formatSpeedHeuristic(rSpeed));
        powerValueView.setText(VehicleTelemetryProtocol.formatPowerRaw(rPower));
        if (rBmsVolt != null && rBmsCurr != null && rBmsVolt.u16() > 0) {
            double volts = rBmsVolt.u16() >= 1000 ? rBmsVolt.u16() / 100.0 : rBmsVolt.u16() / 10.0;
            double amps = rBmsCurr.s16() / 100.0;
            calcPowerView.setText(String.format(Locale.US, "U×I 估算：%.1f W (%.2fV × %.2fA)", volts * amps, volts, amps));
        } else {
            calcPowerView.setText("U×I 估算：等待 0x33/0x34 有效数据");
        }

        StringBuilder bat = new StringBuilder();
        bat.append("保护板电压 [0x33]: ").append(VehicleTelemetryProtocol.formatVoltageHeuristic(rBmsVolt)).append('\n');
        bat.append("整车系统电压 [0xB1]: ").append(VehicleTelemetryProtocol.formatVoltageHeuristic(rSysVolt)).append('\n');
        bat.append("驱动母线电压 [0x3C]: ").append(VehicleTelemetryProtocol.formatVoltageHeuristic(rDrvVolt)).append('\n');
        bat.append("保护板电流 [0x34]: ").append(VehicleTelemetryProtocol.formatCurrentHeuristic(rBmsCurr)).append('\n');
        bat.append("系统整车电流 [0x3E]: ").append(VehicleTelemetryProtocol.formatCurrentHeuristic(rSysCurr)).append('\n');
        bat.append("保护板温度 [0x35]: ").append(VehicleTelemetryProtocol.formatBmsTemps(rBmsTemp)).append('\n');
        bat.append("总电量 [0xB5]: ").append(formatU16(rSocTotal, "%"))
                .append("  保护板电量 [0x32]: ").append(formatU16(rBmsSoc, "%")).append('\n');
        bat.append("锂电1/2 [0xB3]: ").append(formatHexU16(rLi12))
                .append("  锂电3/4 [0xB4]: ").append(formatHexU16(rLi34)).append('\n');
        bat.append("剩余容量 [0x31]: ").append(formatU16(rBmsCap, " mAh?"))
                .append("  保护板状态 [0x30]: ").append(formatHexU16(rBmsStatus)).append('\n');
        bat.append("备用18650 [0x4A/4B]: 电量 ").append(formatU16(r18650Soc, "%"))
                .append(" · ").append(VehicleTelemetryProtocol.formatSmallBatteryVoltage(r18650Volt));
        batteryDetailView.setText(bat.toString());

        VehicleTelemetryProtocol.DecodedRegister rOdo = latestDisRegs.get(0x29);
        VehicleTelemetryProtocol.DecodedRegister rTrip = latestDisRegs.get(0x2F);
        VehicleTelemetryProtocol.DecodedRegister rRunTime = latestDisRegs.get(0x3B);
        VehicleTelemetryProtocol.DecodedRegister rEnergy = latestDisRegs.get(0xBB);
        VehicleTelemetryProtocol.DecodedRegister rRatedRange = latestDisRegs.get(0xBE);
        VehicleTelemetryProtocol.DecodedRegister rPrecRange = latestDisRegs.get(0xC0);
        VehicleTelemetryProtocol.DecodedRegister r26 = latestDisRegs.get(0x26);
        VehicleTelemetryProtocol.DecodedRegister r27 = latestDisRegs.get(0x27);
        VehicleTelemetryProtocol.DecodedRegister r28 = latestDisRegs.get(0x28);
        VehicleTelemetryProtocol.DecodedRegister rB0 = latestDisRegs.get(0xB0);

        StringBuilder trip = new StringBuilder();
        trip.append("总骑行里程 [0x29]: ").append(rOdo == null ? "—"
                : String.format(Locale.US, "%.2f km? (u32=%d)", rOdo.u32() / 1000.0, rOdo.u32())).append('\n');
        trip.append("单次里程 [0x2F]: ").append(formatU16(rTrip, " (raw)"))
                .append("  单次时长 [0x3B]: ").append(formatU16(rRunTime, " s?")).append('\n');
        trip.append("单次能耗 [0xBB]: ").append(formatU16(rEnergy, " Wh?"))
                .append("  精确续航 [0xC0]: ").append(formatU16(rPrecRange, "")).append('\n');
        trip.append("额定续航 [0xBE]: ").append(formatU16(rRatedRange, ""))
                .append("  状态 [0xB0]: ").append(formatHexU16(rB0)).append('\n');
        trip.append("保留观察 [0x26/27/28]: ")
                .append(formatHexU16(r26)).append(" / ")
                .append(formatHexU16(r27)).append(" / ")
                .append(formatHexU16(r28));
        tripDetailView.setText(trip.toString());

        if (secondaryRegs.isEmpty()) {
            secondaryDetailView.setText("尚未探测到扩展板号响应（可点下方「全量扫描快照」触发多板只读探测）。");
        } else {
            StringBuilder sec = new StringBuilder();
            for (Map.Entry<Integer, Map<Integer, VehicleTelemetryProtocol.DecodedRegister>> boardEntry
                    : secondaryRegs.entrySet()) {
                int board = boardEntry.getKey();
                Map<Integer, VehicleTelemetryProtocol.DecodedRegister> regs = boardEntry.getValue();
                sec.append("[").append(VehicleTelemetryProtocol.boardName(board))
                        .append(String.format(Locale.US, " 0x%02X] 共 %d 项：\n", board, regs.size()));
                int shown = 0;
                for (Map.Entry<Integer, VehicleTelemetryProtocol.DecodedRegister> r : regs.entrySet()) {
                    if (!hasNonZeroByte(r.getValue().rawBytes)) {
                        continue;
                    }
                    sec.append(String.format(
                            Locale.US,
                            "  0x%02X=%s (u16=%d, s16=%d)\n",
                            r.getKey(),
                            VehicleTelemetryProtocol.toHex(r.getValue().rawBytes),
                            r.getValue().u16(),
                            r.getValue().s16()
                    ));
                    shown++;
                    if (shown >= 12) {
                        sec.append("  …（完整数据见 JSONL 日志）\n");
                        break;
                    }
                }
                if (shown == 0) {
                    sec.append("  （响应全 0）\n");
                }
            }
            secondaryDetailView.setText(sec.toString().trim());
        }
    }

    private void renderStats() {
        TelemetrySessionLogger.Stats s = logger.getStats();
        int counter = actions.getSessionCounter();
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(
                Locale.US,
                "日志文件：%s (%.1f KB)\n",
                logger.getLogFile().getName(),
                s.bytesWritten / 1024.0
        ));
        sb.append(String.format(
                Locale.US,
                "请求：%d（成功 %d / 失败 %d） · 轮询 %d 轮 · 全量 %d 次 · 打标 %d 次\n",
                s.totalReads, s.okReads, s.failReads, s.liveCycles, s.fullDumpCount, s.markerCount
        ));
        sb.append(String.format(
                Locale.US,
                "会话计数：%d / 65535 · 非匹配帧：%d · 已变 DIS 寄存器：%d 个",
                counter, s.unmatchedFrameCount, s.changedLiveDisRegs.size()
        ));
        statsView.setText(sb.toString());

        StringBuilder raw = new StringBuilder();
        raw.append("【最新 DIS 原始寄存器（非零优先）】\n");
        int shown = 0;
        for (Map.Entry<Integer, VehicleTelemetryProtocol.DecodedRegister> entry : latestDisRegs.entrySet()) {
            VehicleTelemetryProtocol.DecodedRegister d = entry.getValue();
            if (!hasNonZeroByte(d.rawBytes) && shown > 18) {
                continue;
            }
            raw.append(String.format(
                    Locale.US,
                    "0x%02X %-22s %s (u16=%d s16=%d)\n",
                    d.reg,
                    shortName(VehicleTelemetryProtocol.registerName(VehicleTelemetryProtocol.BOARD_DIS, d.reg)),
                    VehicleTelemetryProtocol.toHex(d.rawBytes),
                    d.u16(),
                    d.s16()
            ));
            shown++;
        }
        raw.append("\n【最近日志事件】\n");
        List<String> events = logger.getRecentEvents();
        int start = Math.max(0, events.size() - 18);
        for (int i = events.size() - 1; i >= start; i--) {
            raw.append(events.get(i)).append('\n');
        }
        rawDetailView.setText(raw.toString().trim());
    }

    private void renderTiming() {
        long age = lastSuccessAt == 0 ? -1 : SystemClock.elapsedRealtime() - lastSuccessAt;
        String ageText = age < 0 ? "尚未收到回执"
                : String.format(Locale.US, "上次回执 %s（%.1f 秒前）", lastSuccessWall, age / 1000.0);
        timingView.setText(ageText + " · 日志：" + logger.getLogFile().getName());
    }

    private void updateControls() {
        pollButton.setEnabled(!disconnected && !dumpInProgress);
        pollButton.setAlpha(pollButton.isEnabled() ? 1f : 0.45f);
        pollButton.setText(disconnected ? "已断开" : poller.isRunning() ? "暂停实时轮询" : "开始实时轮询");

        dumpButton.setEnabled(!disconnected);
        dumpButton.setAlpha(dumpButton.isEnabled() ? 1f : 0.45f);
        dumpButton.setText(dumpInProgress ? "取消全量扫描" : "全量扫描快照");
    }

    private LinearLayout buildMarkerRow(Context context, String[] labels) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < labels.length; i++) {
            final String label = labels[i];
            TextView btn = AppUi.button(context, label, false);
            btn.setTextSize(12);
            btn.setMinHeight(dp(40));
            btn.setMinimumHeight(dp(40));
            btn.setPadding(dp(8), dp(6), dp(8), dp(6));
            btn.setOnClickListener(v -> recordMarker(label, ""));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
            if (i > 0) lp.leftMargin = dp(6);
            row.addView(btn, lp);
        }
        return row;
    }

    private TextView monoText(Context context, String content) {
        TextView view = AppUi.text(context, content, 12, AppUi.MUTED);
        view.setTypeface(Typeface.MONOSPACE);
        view.setLineSpacing(dp(4), 1f);
        view.setTextIsSelectable(true);
        return view;
    }

    private static Map<Integer, VehicleTelemetryProtocol.DecodedRegister> toMap(
            List<VehicleTelemetryProtocol.DecodedRegister> list
    ) {
        Map<Integer, VehicleTelemetryProtocol.DecodedRegister> map = new LinkedHashMap<>();
        for (VehicleTelemetryProtocol.DecodedRegister d : list) {
            map.put(d.reg, d);
        }
        return map;
    }

    private static boolean hasNonZeroByte(byte[] data) {
        if (data == null) return false;
        for (byte b : data) {
            if (b != 0) return true;
        }
        return false;
    }

    private static String formatU16(VehicleTelemetryProtocol.DecodedRegister r, String suffix) {
        if (r == null) return "—";
        return r.u16() + suffix;
    }

    private static String formatHexU16(VehicleTelemetryProtocol.DecodedRegister r) {
        if (r == null) return "—";
        return String.format(Locale.US, "0x%04X (%d)", r.u16(), r.u16());
    }

    private static String shortName(String name) {
        if (name == null) return "";
        return name.length() <= 22 ? name : name.substring(0, 21) + "…";
    }

    private int dp(int value) {
        return AppUi.dp(getContext(), value);
    }
}
