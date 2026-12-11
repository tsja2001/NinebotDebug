package com.reawork.tftpatcher;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Incremental JSONL (NDJSON) telemetry recorder for offline vehicle protocol analysis.
 * Records every raw BLE TX/RX frame, latency, Encryption2 counter, decoded registers,
 * cross-cycle diffs, unmatched frames, full dumps, and user scene markers.
 */
final class TelemetrySessionLogger {
    private final File logFile;
    private final long startedAtMs;
    private final String sessionId;
    private final Object lock = new Object();

    private BufferedOutputStream out;
    private boolean closed;
    private long seq;
    private long totalReads;
    private long okReads;
    private long failReads;
    private long liveCycles;
    private long markerCount;
    private long fullDumpCount;
    private long unmatchedFrameCount;
    private long bytesWritten;

    private final Set<Integer> respondingBoards = new LinkedHashSet<>();
    private final Map<Integer, byte[]> lastLiveDisValues = new LinkedHashMap<>();
    private final Set<Integer> changedLiveDisRegs = new LinkedHashSet<>();
    private final List<String> recentEvents = new ArrayList<>();
    private static final int MAX_RECENT_EVENTS = 60;

    TelemetrySessionLogger(File logFile, String sessionId) throws IOException {
        if (logFile == null) {
            throw new IllegalArgumentException("logFile is null");
        }
        File parent = logFile.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        this.logFile = logFile;
        this.sessionId = sessionId == null ? "session" : sessionId;
        this.startedAtMs = System.currentTimeMillis();
        this.out = new BufferedOutputStream(new FileOutputStream(logFile, false), 8192);
    }

    File getLogFile() {
        return logFile;
    }

    String getSessionId() {
        return sessionId;
    }

    void logSessionStart(
            String appVersion,
            String vehicleModel,
            String serialPrefix,
            String maskedSerial,
            String selectedProfile,
            int negotiatedMtu
    ) {
        StringBuilder json = new StringBuilder(320);
        beginRecord(json, "session_start");
        appendField(json, "session_id", sessionId);
        appendField(json, "app_version", appVersion);
        appendField(json, "vehicle_model", vehicleModel);
        appendField(json, "serial_prefix", serialPrefix);
        appendField(json, "masked_serial", maskedSerial);
        appendField(json, "selected_profile", selectedProfile);
        appendField(json, "mtu", negotiatedMtu);
        appendField(json, "mode", "read_only_cmd_01");
        endAndWrite(json, "会话开始 · " + safe(vehicleModel) + " (" + safe(serialPrefix) + ") MTU=" + negotiatedMtu);
    }

    void logRegisterRead(String phase, VehicleTelemetryProtocol.RegisterReadResult result) {
        if (result == null) {
            return;
        }
        synchronized (lock) {
            totalReads++;
            if (result.isSuccess()) {
                okReads++;
                respondingBoards.add(result.boardId & 0xFF);
            } else {
                failReads++;
            }
        }
        StringBuilder json = new StringBuilder(384);
        beginRecord(json, "rx_tx");
        appendField(json, "phase", phase);
        appendField(json, "board", String.format(Locale.US, "0x%02X", result.boardId & 0xFF));
        appendField(json, "board_name", VehicleTelemetryProtocol.boardName(result.boardId));
        appendField(json, "reg", String.format(Locale.US, "0x%02X", result.startReg & 0xFF));
        appendField(json, "block", result.blockName);
        appendField(json, "req_len", result.requestedLength);
        appendField(json, "ok", result.isSuccess());
        appendField(json, "latency_ms", result.latencyMs);
        appendField(json, "tx_cnt", result.requestCounter);
        appendField(json, "rx_cnt", result.replyCounter);
        appendField(json, "tx_hex", VehicleTelemetryProtocol.toHex(result.txPlain));
        appendField(json, "rx_hex", VehicleTelemetryProtocol.toHex(result.rxPlain));
        appendField(json, "payload_hex", VehicleTelemetryProtocol.toHex(result.payload));
        appendField(json, "payload_len", result.payload.length);
        if (result.error != null) {
            appendField(json, "error", result.error);
        }
        if (result.payload.length >= 2) {
            int u16 = (result.payload[0] & 0xFF) | ((result.payload[1] & 0xFF) << 8);
            appendField(json, "u16_0", u16);
            appendField(json, "s16_0", (short) u16);
        }
        if (result.payload.length >= 4) {
            long u32 = (result.payload[0] & 0xFFL)
                    | ((result.payload[1] & 0xFFL) << 8)
                    | ((result.payload[2] & 0xFFL) << 16)
                    | ((result.payload[3] & 0xFFL) << 24);
            appendField(json, "u32_0", u32);
        }
        String preview = null;
        if (!result.isSuccess() && !"probe".equals(phase)) {
            preview = String.format(
                    Locale.US,
                    "[%s] %s[0x%02X] len=%d 失败: %s",
                    phase,
                    VehicleTelemetryProtocol.boardName(result.boardId),
                    result.startReg & 0xFF,
                    result.requestedLength,
                    safe(result.error)
            );
        }
        endAndWrite(json, preview);
    }

    void logUnmatchedFrame(int replyCounter, byte[] plainFrame) {
        if (plainFrame == null) {
            return;
        }
        synchronized (lock) {
            unmatchedFrameCount++;
        }
        StringBuilder json = new StringBuilder(256);
        beginRecord(json, "unmatched_frame");
        appendField(json, "rx_cnt", replyCounter);
        appendField(json, "len", plainFrame.length);
        if (plainFrame.length >= 7) {
            appendField(json, "src", String.format(Locale.US, "0x%02X", plainFrame[3] & 0xFF));
            appendField(json, "dst", String.format(Locale.US, "0x%02X", plainFrame[4] & 0xFF));
            appendField(json, "cmd", String.format(Locale.US, "0x%02X", plainFrame[5] & 0xFF));
            appendField(json, "arg", String.format(Locale.US, "0x%02X", plainFrame[6] & 0xFF));
        }
        appendField(json, "plain_hex", VehicleTelemetryProtocol.toHex(plainFrame));
        endAndWrite(
                json,
                "收到非匹配帧 cnt=" + replyCounter + " hex=" + VehicleTelemetryProtocol.toHex(plainFrame)
        );
    }

    List<String> logLiveCycle(Map<Integer, VehicleTelemetryProtocol.DecodedRegister> disRegs, long cycleMs) {
        List<String> changedInCycle = new ArrayList<>();
        synchronized (lock) {
            liveCycles++;
            for (Map.Entry<Integer, VehicleTelemetryProtocol.DecodedRegister> entry : disRegs.entrySet()) {
                int reg = entry.getKey();
                byte[] cur = entry.getValue().rawBytes;
                byte[] prev = lastLiveDisValues.get(reg);
                if (prev != null && !Arrays.equals(prev, cur)) {
                    changedLiveDisRegs.add(reg);
                    changedInCycle.add(String.format(
                            Locale.US,
                            "0x%02X:%s->%s",
                            reg,
                            VehicleTelemetryProtocol.toHex(prev),
                            VehicleTelemetryProtocol.toHex(cur)
                    ));
                }
                lastLiveDisValues.put(reg, cur.clone());
            }
        }
        StringBuilder json = new StringBuilder(512);
        beginRecord(json, "live_cycle");
        appendField(json, "cycle", liveCycles);
        appendField(json, "cycle_ms", cycleMs);
        appendField(json, "reg_count", disRegs.size());
        json.append(",\"dis\":{");
        boolean first = true;
        for (Map.Entry<Integer, VehicleTelemetryProtocol.DecodedRegister> entry : disRegs.entrySet()) {
            if (!first) json.append(',');
            first = false;
            int reg = entry.getKey();
            VehicleTelemetryProtocol.DecodedRegister d = entry.getValue();
            json.append('"').append(String.format(Locale.US, "0x%02X", reg)).append("\":{");
            json.append("\"hex\":\"").append(VehicleTelemetryProtocol.toHex(d.rawBytes)).append('"');
            json.append(",\"u16\":").append(d.u16());
            json.append(",\"s16\":").append(d.s16());
            if (d.rawBytes.length >= 4) {
                json.append(",\"u32\":").append(d.u32());
            }
            json.append('}');
        }
        json.append('}');
        json.append(",\"changed\":[");
        for (int i = 0; i < changedInCycle.size(); i++) {
            if (i > 0) json.append(',');
            json.append('"').append(escapeJson(changedInCycle.get(i))).append('"');
        }
        json.append(']');
        String preview = changedInCycle.isEmpty()
                ? null
                : "第" + liveCycles + "轮变化(" + changedInCycle.size() + "): "
                + joinLimited(changedInCycle, 4);
        endAndWrite(json, preview);
        return changedInCycle;
    }

    void logFullDumpStart(String reason) {
        synchronized (lock) {
            fullDumpCount++;
        }
        StringBuilder json = new StringBuilder(160);
        beginRecord(json, "full_dump_start");
        appendField(json, "dump_index", fullDumpCount);
        appendField(json, "reason", reason);
        endAndWrite(json, "开始全量快照扫描 #" + fullDumpCount + " (" + safe(reason) + ")");
    }

    void logFullDumpRegister(int boardId, VehicleTelemetryProtocol.DecodedRegister reg) {
        if (reg == null) {
            return;
        }
        StringBuilder json = new StringBuilder(220);
        beginRecord(json, "full_dump_reg");
        appendField(json, "dump_index", fullDumpCount);
        appendField(json, "board", String.format(Locale.US, "0x%02X", boardId & 0xFF));
        appendField(json, "board_name", VehicleTelemetryProtocol.boardName(boardId));
        appendField(json, "reg", String.format(Locale.US, "0x%02X", reg.reg & 0xFF));
        appendField(json, "name", VehicleTelemetryProtocol.registerName(boardId, reg.reg));
        appendField(json, "len", reg.rawBytes.length);
        appendField(json, "hex", VehicleTelemetryProtocol.toHex(reg.rawBytes));
        appendField(json, "u16", reg.u16());
        appendField(json, "s16", reg.s16());
        if (reg.rawBytes.length >= 4) {
            appendField(json, "u32", reg.u32());
        }
        endAndWrite(json, null);
    }

    void logFullDumpEnd(int totalRegsCaptured, int nonZeroRegs, List<Integer> boardsResponded, long durationMs) {
        StringBuilder json = new StringBuilder(256);
        beginRecord(json, "full_dump_end");
        appendField(json, "dump_index", fullDumpCount);
        appendField(json, "total_regs", totalRegsCaptured);
        appendField(json, "non_zero_regs", nonZeroRegs);
        appendField(json, "duration_ms", durationMs);
        json.append(",\"boards\":[");
        for (int i = 0; i < boardsResponded.size(); i++) {
            if (i > 0) json.append(',');
            int b = boardsResponded.get(i) & 0xFF;
            json.append('"').append(String.format(Locale.US, "0x%02X(%s)", b, VehicleTelemetryProtocol.boardName(b))).append('"');
        }
        json.append(']');
        endAndWrite(
                json,
                String.format(
                        Locale.US,
                        "全量扫描完成 #%d：捕获 %d 项（非零 %d），耗时 %.1fs，响应板号 %s",
                        fullDumpCount,
                        totalRegsCaptured,
                        nonZeroRegs,
                        durationMs / 1000.0,
                        formatBoards(boardsResponded)
                )
        );
    }

    void logMarker(String tag, String note) {
        synchronized (lock) {
            markerCount++;
        }
        StringBuilder json = new StringBuilder(220);
        beginRecord(json, "marker");
        appendField(json, "marker_index", markerCount);
        appendField(json, "tag", tag);
        if (note != null && !note.isEmpty()) {
            appendField(json, "note", note);
        }
        String summary = "★ 场景打标 #" + markerCount + " [" + safe(tag) + "]"
                + (note != null && !note.isEmpty() ? " " + note : "");
        endAndWrite(json, summary);
    }

    void logEvent(String eventName, String detail) {
        StringBuilder json = new StringBuilder(200);
        beginRecord(json, "event");
        appendField(json, "name", eventName);
        appendField(json, "detail", detail);
        endAndWrite(json, safe(eventName) + ": " + safe(detail));
    }

    Stats getStats() {
        synchronized (lock) {
            return new Stats(
                    totalReads,
                    okReads,
                    failReads,
                    liveCycles,
                    markerCount,
                    fullDumpCount,
                    unmatchedFrameCount,
                    bytesWritten,
                    new ArrayList<>(respondingBoards),
                    new ArrayList<>(changedLiveDisRegs)
            );
        }
    }

    List<String> getRecentEvents() {
        synchronized (lock) {
            return new ArrayList<>(recentEvents);
        }
    }

    String buildSummaryText() {
        Stats s = getStats();
        StringBuilder sb = new StringBuilder(1024);
        sb.append("NinebotDebug 只读遥测日志摘要\n");
        sb.append("会话 ID: ").append(sessionId).append('\n');
        sb.append("日志文件: ").append(logFile.getName())
                .append(String.format(Locale.US, " (%.1f KB)\n", s.bytesWritten / 1024.0));
        sb.append(String.format(
                Locale.US,
                "读请求统计: 总计 %d（成功 %d / 失败 %d），实时轮询 %d 轮，全量扫描 %d 次，打标 %d 次，非匹配帧 %d\n",
                s.totalReads, s.okReads, s.failReads, s.liveCycles, s.fullDumpCount, s.markerCount, s.unmatchedFrameCount
        ));
        sb.append("响应板号: ").append(formatBoards(s.respondingBoards)).append('\n');
        sb.append("轮询期间发生变化的 DIS 寄存器: ");
        if (s.changedLiveDisRegs.isEmpty()) {
            sb.append("暂无");
        } else {
            for (int i = 0; i < s.changedLiveDisRegs.size(); i++) {
                if (i > 0) sb.append(", ");
                int reg = s.changedLiveDisRegs.get(i);
                sb.append(String.format(Locale.US, "0x%02X(%s)", reg, VehicleTelemetryProtocol.registerName(VehicleTelemetryProtocol.BOARD_DIS, reg)));
            }
        }
        sb.append("\n\n最近日志事件:\n");
        for (String line : getRecentEvents()) {
            sb.append("  ").append(line).append('\n');
        }
        return sb.toString();
    }

    long copyLogTo(OutputStream destination) throws IOException {
        synchronized (lock) {
            if (out != null && !closed) {
                out.flush();
            }
        }
        long copied = 0;
        byte[] buffer = new byte[8192];
        try (FileInputStream in = new FileInputStream(logFile)) {
            int read;
            while ((read = in.read(buffer)) > 0) {
                destination.write(buffer, 0, read);
                copied += read;
            }
        }
        destination.flush();
        return copied;
    }

    void close() {
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            if (out != null) {
                try {
                    out.flush();
                } catch (IOException ignored) {
                }
                try {
                    out.close();
                } catch (IOException ignored) {
                }
                out = null;
            }
        }
    }

    private void beginRecord(StringBuilder json, String type) {
        long now = System.currentTimeMillis();
        long currentSeq;
        synchronized (lock) {
            currentSeq = ++seq;
        }
        json.append("{\"seq\":").append(currentSeq);
        json.append(",\"ts\":\"").append(formatIsoTimestamp(now)).append('"');
        json.append(",\"mono_ms\":").append(now - startedAtMs);
        json.append(",\"type\":\"").append(escapeJson(type)).append('"');
    }

    private void endAndWrite(StringBuilder json, String eventPreview) {
        json.append("}\n");
        byte[] bytes = json.toString().getBytes(StandardCharsets.UTF_8);
        synchronized (lock) {
            if (eventPreview != null && !eventPreview.isEmpty()) {
                String clock = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date());
                recentEvents.add(clock + " " + eventPreview);
                while (recentEvents.size() > MAX_RECENT_EVENTS) {
                    recentEvents.remove(0);
                }
            }
            if (closed || out == null) {
                return;
            }
            try {
                out.write(bytes);
                out.flush();
                bytesWritten += bytes.length;
            } catch (IOException ignored) {
            }
        }
    }

    private static void appendField(StringBuilder json, String key, String value) {
        json.append(",\"").append(escapeJson(key)).append("\":\"").append(escapeJson(value == null ? "" : value)).append('"');
    }

    private static void appendField(StringBuilder json, String key, long value) {
        json.append(",\"").append(escapeJson(key)).append("\":").append(value);
    }

    private static void appendField(StringBuilder json, String key, boolean value) {
        json.append(",\"").append(escapeJson(key)).append("\":").append(value ? "true" : "false");
    }

    static String escapeJson(String input) {
        if (input == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(input.length() + 8);
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\b':
                    sb.append("\\b");
                    break;
                case '\f':
                    sb.append("\\f");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                    break;
            }
        }
        return sb.toString();
    }

    private static String formatIsoTimestamp(long epochMs) {
        return new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(new Date(epochMs));
    }

    private static String formatBoards(List<Integer> boards) {
        if (boards == null || boards.isEmpty()) {
            return "无";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < boards.size(); i++) {
            if (i > 0) sb.append(", ");
            int b = boards.get(i) & 0xFF;
            sb.append(String.format(Locale.US, "0x%02X(%s)", b, VehicleTelemetryProtocol.boardName(b)));
        }
        return sb.toString();
    }

    private static String joinLimited(List<String> list, int limit) {
        StringBuilder sb = new StringBuilder();
        int n = Math.min(list.size(), limit);
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(", ");
            sb.append(list.get(i));
        }
        if (list.size() > limit) {
            sb.append(" …(+").append(list.size() - limit).append(')');
        }
        return sb.toString();
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    static final class Stats {
        final long totalReads;
        final long okReads;
        final long failReads;
        final long liveCycles;
        final long markerCount;
        final long fullDumpCount;
        final long unmatchedFrameCount;
        final long bytesWritten;
        final List<Integer> respondingBoards;
        final List<Integer> changedLiveDisRegs;

        Stats(
                long totalReads,
                long okReads,
                long failReads,
                long liveCycles,
                long markerCount,
                long fullDumpCount,
                long unmatchedFrameCount,
                long bytesWritten,
                List<Integer> respondingBoards,
                List<Integer> changedLiveDisRegs
        ) {
            this.totalReads = totalReads;
            this.okReads = okReads;
            this.failReads = failReads;
            this.liveCycles = liveCycles;
            this.markerCount = markerCount;
            this.fullDumpCount = fullDumpCount;
            this.unmatchedFrameCount = unmatchedFrameCount;
            this.bytesWritten = bytesWritten;
            this.respondingBoards = Collections.unmodifiableList(respondingBoards);
            this.changedLiveDisRegs = Collections.unmodifiableList(changedLiveDisRegs);
        }
    }
}
