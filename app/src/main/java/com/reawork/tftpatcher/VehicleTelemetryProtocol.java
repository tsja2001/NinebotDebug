package com.reawork.tftpatcher;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Read-only Ninebot Protocol v2 telemetry definitions and decoders.
 *
 * All requests strictly use CMD_READ (0x01) and never modify controller state or Flash.
 * Register layout for DIS (0x01) is verified against MZ3 30 stock firmware (v2.37.8412).
 */
final class VehicleTelemetryProtocol {
    static final int PROTOCOL2_BT_ID = 0x3E;
    static final int CMD_READ = 0x01;
    static final int CMD_READ_ACK = 0x04;

    static final int BOARD_DIS = 0x01;
    static final int BOARD_ECU = 0x16;
    static final int BOARD_ESC = 0x20;
    static final int BOARD_BMS1 = 0x22;
    static final int BOARD_TFT = 0x23;
    static final int BOARD_BMS2 = 0x24;

    static final int MAX_READ_BYTES = 64;

    private VehicleTelemetryProtocol() {
    }

    static final class ReadBlock {
        final int boardId;
        final int startReg;
        final int byteLength;
        final String name;
        final int[] regLengths;

        ReadBlock(int boardId, int startReg, int byteLength, String name, int[] regLengths) {
            this.boardId = boardId;
            this.startReg = startReg;
            this.byteLength = byteLength;
            this.name = name;
            this.regLengths = regLengths;
        }

        List<ReadBlock> splitSingleRegisters() {
            List<ReadBlock> result = new ArrayList<>();
            int reg = startReg;
            if (regLengths != null && regLengths.length > 0) {
                for (int len : regLengths) {
                    result.add(new ReadBlock(
                            boardId,
                            reg,
                            len,
                            String.format(Locale.US, "%s[0x%02X]", name, reg),
                            new int[]{len}
                    ));
                    reg += Math.max(1, len / 2);
                }
            } else {
                int remaining = byteLength;
                while (remaining > 0) {
                    int step = Math.min(2, remaining);
                    result.add(new ReadBlock(
                            boardId,
                            reg,
                            step,
                            String.format(Locale.US, "%s[0x%02X]", name, reg),
                            new int[]{step}
                    ));
                    reg += 1;
                    remaining -= step;
                }
            }
            return result;
        }
    }

    static final class RegisterReadResult {
        final int boardId;
        final int startReg;
        final int requestedLength;
        final String blockName;
        final byte[] txPlain;
        final byte[] rxPlain;
        final byte[] payload;
        final long latencyMs;
        final int requestCounter;
        final int replyCounter;
        final String error;

        RegisterReadResult(
                int boardId,
                int startReg,
                int requestedLength,
                String blockName,
                byte[] txPlain,
                byte[] rxPlain,
                byte[] payload,
                long latencyMs,
                int requestCounter,
                int replyCounter,
                String error
        ) {
            this.boardId = boardId;
            this.startReg = startReg;
            this.requestedLength = requestedLength;
            this.blockName = blockName;
            this.txPlain = txPlain == null ? new byte[0] : txPlain.clone();
            this.rxPlain = rxPlain == null ? new byte[0] : rxPlain.clone();
            this.payload = payload == null ? new byte[0] : payload.clone();
            this.latencyMs = latencyMs;
            this.requestCounter = requestCounter;
            this.replyCounter = replyCounter;
            this.error = error;
        }

        boolean isSuccess() {
            return error == null && payload.length > 0;
        }
    }

    static final class DecodedRegister {
        final int boardId;
        final int reg;
        final byte[] rawBytes;

        DecodedRegister(int boardId, int reg, byte[] rawBytes) {
            this.boardId = boardId;
            this.reg = reg;
            this.rawBytes = rawBytes.clone();
        }

        int u16() {
            if (rawBytes.length < 2) {
                return rawBytes.length == 1 ? (rawBytes[0] & 0xFF) : 0;
            }
            return (rawBytes[0] & 0xFF) | ((rawBytes[1] & 0xFF) << 8);
        }

        int s16() {
            return (short) u16();
        }

        long u32() {
            if (rawBytes.length < 4) {
                return u16() & 0xFFFFFFFFL;
            }
            return (rawBytes[0] & 0xFFL)
                    | ((rawBytes[1] & 0xFFL) << 8)
                    | ((rawBytes[2] & 0xFFL) << 16)
                    | ((rawBytes[3] & 0xFFL) << 24);
        }

        int byteAt(int index) {
            return index >= 0 && index < rawBytes.length ? (rawBytes[index] & 0xFF) : 0;
        }
    }

    /**
     * Compact zero-gap live polling blocks on DIS (0x01).
     * Total 5 packets per cycle (~150-350ms), keeping Encryption2 counter usage minimal.
     */
    static final List<ReadBlock> LIVE_DIS_BLOCKS = Collections.unmodifiableList(Arrays.asList(
            new ReadBlock(BOARD_DIS, 0x2F, 32, "DIS_BMS_DRIVE_2F_3E", repeat(2, 16)),
            new ReadBlock(BOARD_DIS, 0xB0, 14, "DIS_CORE_B0_B6", repeat(2, 7)),
            new ReadBlock(BOARD_DIS, 0xB9, 16, "DIS_POWER_B9_C0", repeat(2, 8)),
            new ReadBlock(BOARD_DIS, 0x26, 10, "DIS_ODO_26_29", new int[]{2, 2, 2, 4}),
            new ReadBlock(BOARD_DIS, 0x4A, 8, "DIS_AUX_4A_4D", repeat(2, 4))
    ));

    /**
     * All 178 valid MZ3 30 DIS (0x01) registers (0x00..0xFD), split into safe <= 16B zero-gap blocks.
     */
    static final List<ReadBlock> FULL_DIS_DUMP_BLOCKS = Collections.unmodifiableList(buildFullDisDumpBlocks());

    /**
     * Read-only probe blocks for secondary Ninebot bus controllers (ESC, BMS1, BMS2, TFT, ECU).
     */
    static final List<ReadBlock> SECONDARY_BOARD_PROBES = Collections.unmodifiableList(Arrays.asList(
            // ESC / MCU (0x20)
            new ReadBlock(BOARD_ESC, 0x10, 14, "ESC_SN_10", null),
            new ReadBlock(BOARD_ESC, 0x1A, 2, "ESC_FW_1A", new int[]{2}),
            new ReadBlock(BOARD_ESC, 0x20, 16, "ESC_LIVE_20_27", repeat(2, 8)),
            new ReadBlock(BOARD_ESC, 0x28, 16, "ESC_LIVE_28_2F", repeat(2, 8)),
            new ReadBlock(BOARD_ESC, 0x30, 16, "ESC_LIVE_30_37", repeat(2, 8)),
            new ReadBlock(BOARD_ESC, 0x38, 16, "ESC_LIVE_38_3F", repeat(2, 8)),
            new ReadBlock(BOARD_ESC, 0xB0, 16, "ESC_TELEM_B0_B7", repeat(2, 8)),
            new ReadBlock(BOARD_ESC, 0xB8, 16, "ESC_TELEM_B8_BF", repeat(2, 8)),

            // BMS1 (0x22)
            new ReadBlock(BOARD_BMS1, 0x10, 14, "BMS1_SN_10", null),
            new ReadBlock(BOARD_BMS1, 0x17, 4, "BMS1_FW_CAP_17_18", new int[]{2, 2}),
            new ReadBlock(BOARD_BMS1, 0x30, 16, "BMS1_LIVE_30_37", repeat(2, 8)),
            new ReadBlock(BOARD_BMS1, 0x40, 16, "BMS1_CELL_01_08", repeat(2, 8)),
            new ReadBlock(BOARD_BMS1, 0x48, 16, "BMS1_CELL_09_16", repeat(2, 8)),
            new ReadBlock(BOARD_BMS1, 0x50, 16, "BMS1_CELL_17_24", repeat(2, 8)),

            // BMS2 (0x24)
            new ReadBlock(BOARD_BMS2, 0x30, 16, "BMS2_LIVE_30_37", repeat(2, 8)),
            new ReadBlock(BOARD_BMS2, 0x40, 16, "BMS2_CELL_01_08", repeat(2, 8)),

            // TFT (0x23) - strictly read-only info registers (never touch 0xE3 which toggles Wi-Fi AP)
            new ReadBlock(BOARD_TFT, 0x10, 14, "TFT_SN_10", null),
            new ReadBlock(BOARD_TFT, 0x1A, 2, "TFT_FW_1A", new int[]{2}),

            // ECU / IoT (0x16)
            new ReadBlock(BOARD_ECU, 0x10, 14, "ECU_SN_10", null),
            new ReadBlock(BOARD_ECU, 0x1A, 2, "ECU_FW_1A", new int[]{2}),
            new ReadBlock(BOARD_ECU, 0x30, 16, "ECU_INFO_30_37", repeat(2, 8))
    ));

    private static final Map<Integer, String> DIS_REGISTER_NAMES = buildDisRegisterNames();

    private static List<ReadBlock> buildFullDisDumpBlocks() {
        List<ReadBlock> list = new ArrayList<>();
        // Exact contiguous ranges verified from MZ3_30_original.bin 0x0595F4 descriptor table
        list.add(new ReadBlock(BOARD_DIS, 0x00, 16, "DIS_00_07", repeat(2, 8)));
        list.add(new ReadBlock(BOARD_DIS, 0x08, 16, "DIS_08_0F", repeat(2, 8)));
        list.add(new ReadBlock(BOARD_DIS, 0x17, 2, "DIS_17", new int[]{2}));
        list.add(new ReadBlock(BOARD_DIS, 0x1A, 16, "DIS_1A_21", repeat(2, 8)));
        list.add(new ReadBlock(BOARD_DIS, 0x22, 14, "DIS_22_28", repeat(2, 7)));
        list.add(new ReadBlock(BOARD_DIS, 0x29, 4, "DIS_29_ODO", new int[]{4}));
        list.add(new ReadBlock(BOARD_DIS, 0x2B, 4, "DIS_2B", new int[]{4}));
        list.add(new ReadBlock(BOARD_DIS, 0x2D, 4, "DIS_2D", new int[]{4}));
        list.add(new ReadBlock(BOARD_DIS, 0x2F, 16, "DIS_2F_36", repeat(2, 8)));
        list.add(new ReadBlock(BOARD_DIS, 0x37, 16, "DIS_37_3E", repeat(2, 8)));
        list.add(new ReadBlock(BOARD_DIS, 0x3F, 16, "DIS_3F_46", repeat(2, 8)));
        list.add(new ReadBlock(BOARD_DIS, 0x47, 18, "DIS_47_4F", repeat(2, 9)));
        list.add(new ReadBlock(BOARD_DIS, 0x5A, 12, "DIS_5A_5F", repeat(2, 6)));
        list.add(new ReadBlock(BOARD_DIS, 0x68, 12, "DIS_68_6D", repeat(2, 6)));
        list.add(new ReadBlock(BOARD_DIS, 0x70, 16, "DIS_70_77", repeat(2, 8)));
        list.add(new ReadBlock(BOARD_DIS, 0x78, 16, "DIS_78_7F", repeat(2, 8)));
        list.add(new ReadBlock(BOARD_DIS, 0x80, 16, "DIS_80_87", repeat(2, 8)));
        list.add(new ReadBlock(BOARD_DIS, 0x88, 10, "DIS_88_8C", repeat(2, 5)));
        list.add(new ReadBlock(BOARD_DIS, 0x8E, 12, "DIS_8E_93", repeat(2, 6)));
        list.add(new ReadBlock(BOARD_DIS, 0x94, 4, "DIS_94", new int[]{4}));
        list.add(new ReadBlock(BOARD_DIS, 0x96, 4, "DIS_96", new int[]{4}));
        list.add(new ReadBlock(BOARD_DIS, 0x98, 16, "DIS_98_9F", repeat(2, 8)));
        list.add(new ReadBlock(BOARD_DIS, 0xA0, 16, "DIS_A0_A7", repeat(2, 8)));
        list.add(new ReadBlock(BOARD_DIS, 0xA8, 8, "DIS_A8_AB", repeat(2, 4)));
        list.add(new ReadBlock(BOARD_DIS, 0xAD, 16, "DIS_AD_B4", repeat(2, 8)));
        list.add(new ReadBlock(BOARD_DIS, 0xB5, 4, "DIS_B5_B6", repeat(2, 2)));
        list.add(new ReadBlock(BOARD_DIS, 0xB7, 4, "DIS_B7", new int[]{4}));
        list.add(new ReadBlock(BOARD_DIS, 0xB9, 16, "DIS_B9_C0", repeat(2, 8)));
        list.add(new ReadBlock(BOARD_DIS, 0xCE, 14, "DIS_CE_D4", repeat(2, 7)));
        list.add(new ReadBlock(BOARD_DIS, 0xD9, 2, "DIS_D9", new int[]{2}));
        list.add(new ReadBlock(BOARD_DIS, 0xE0, 2, "DIS_E0", new int[]{2}));
        list.add(new ReadBlock(BOARD_DIS, 0xEE, 4, "DIS_EE_EF", repeat(2, 2)));
        list.add(new ReadBlock(BOARD_DIS, 0xF1, 14, "DIS_F1_F7", repeat(2, 7)));
        list.add(new ReadBlock(BOARD_DIS, 0xF9, 6, "DIS_F9_FB", repeat(2, 3)));
        list.add(new ReadBlock(BOARD_DIS, 0xFD, 2, "DIS_FD", new int[]{2}));
        list.add(new ReadBlock(BOARD_DIS, 0xFE, 2, "DIS_FE_TOGGLE", new int[]{2}));
        return list;
    }

    private static Map<Integer, String> buildDisRegisterNames() {
        Map<Integer, String> map = new LinkedHashMap<>();
        map.put(0x1C, "vcu_dvr_alarm_code1");
        map.put(0x1D, "vcu_bool1");
        map.put(0x1F, "vcu_li_bat_count");
        map.put(0x26, "dis_reg_26");
        map.put(0x27, "dis_reg_27");
        map.put(0x28, "dis_reg_28");
        map.put(0x29, "vcu_rid_mil (总里程)");
        map.put(0x2F, "vcu_rid_mil_sig (单次里程)");
        map.put(0x30, "bms_status (保护板状态)");
        map.put(0x31, "bms_rem_cap (剩余容量)");
        map.put(0x32, "bms_soc (保护板电量)");
        map.put(0x33, "bms_voltage (保护板电压 0.01V)");
        map.put(0x34, "bms_current (保护板电流 0.01A)");
        map.put(0x35, "bms_temp (保护板温度 -20°C)");
        map.put(0x37, "vcu_bool2");
        map.put(0x3B, "vcu_run_tim_sig (单次时长)");
        map.put(0x3C, "vcu_nbinf_drv_volt (驱动电压)");
        map.put(0x3E, "vcu_nbinf_sys_cur (系统电流)");
        map.put(0x40, "vcu_start_mode");
        map.put(0x4A, "vcu_18650_soc (18650电量)");
        map.put(0x4B, "vcu_18650_volt (18650电压)");
        map.put(0x4C, "vcu_ecu_fw");
        map.put(0x4D, "vcu_ecu_bool");
        map.put(0x74, "vcu_bms_chg_soc");
        map.put(0x84, "vcu_nb_ctl_bool1");
        map.put(0x9C, "vcu_bool3");
        map.put(0x9F, "vcu_bool4");
        map.put(0xAA, "vcu_nb_ctl_bool2");
        map.put(0xB0, "dis_status_b0");
        map.put(0xB1, "vcu_sys_volt (系统电压)");
        map.put(0xB2, "dis_reg_b2");
        map.put(0xB3, "vcu_li_btc12 (锂电1/2电量)");
        map.put(0xB4, "vcu_li_btc34 (锂电3/4电量)");
        map.put(0xB5, "vcu_btc (整车总电量)");
        map.put(0xB6, "vcu_speed (实时车速)");
        map.put(0xBB, "vcu_energy_sig (单次能耗)");
        map.put(0xBD, "vcu_sys_power (实时功率)");
        map.put(0xBE, "vcu_rated_mil (额定续航)");
        map.put(0xC0, "vcu_precision_range (精确续航)");
        map.put(0xFD, "vcu_nb_ctl_bool4");
        map.put(0xFE, "mz3_speed_toggle");
        return Collections.unmodifiableMap(map);
    }

    static String boardName(int boardId) {
        switch (boardId & 0xFF) {
            case BOARD_DIS:
                return "DIS/VCU";
            case BOARD_ECU:
                return "ECU";
            case BOARD_ESC:
                return "ESC/MCU";
            case BOARD_BMS1:
                return "BMS1";
            case BOARD_TFT:
                return "TFT";
            case BOARD_BMS2:
                return "BMS2";
            default:
                return String.format(Locale.US, "BOARD_0x%02X", boardId & 0xFF);
        }
    }

    static String registerName(int boardId, int reg) {
        if ((boardId & 0xFF) == BOARD_DIS) {
            String known = DIS_REGISTER_NAMES.get(reg & 0xFF);
            if (known != null) {
                return known;
            }
        }
        return String.format(Locale.US, "%s[0x%02X]", boardName(boardId), reg & 0xFF);
    }

    static byte[] buildReadRequest(int boardId, int reg, int byteLength) {
        if (boardId < 0 || boardId > 0xFF) {
            throw new IllegalArgumentException("Invalid boardId: " + boardId);
        }
        if (reg < 0 || reg > 0xFF) {
            throw new IllegalArgumentException("Invalid register: " + reg);
        }
        if (byteLength < 1 || byteLength > MAX_READ_BYTES) {
            throw new IllegalArgumentException("Invalid read length: " + byteLength);
        }
        return new byte[]{
                0x5A,
                (byte) 0xA5,
                0x01,
                (byte) PROTOCOL2_BT_ID,
                (byte) (boardId & 0xFF),
                (byte) CMD_READ,
                (byte) (reg & 0xFF),
                (byte) (byteLength & 0xFF)
        };
    }

    static boolean isReadReply(byte[] frame, int expectedBoardId, int expectedReg) {
        if (frame == null || frame.length < 7) {
            return false;
        }
        if ((frame[0] & 0xFF) != 0x5A || (frame[1] & 0xFF) != 0xA5) {
            return false;
        }
        int payloadLen = frame[2] & 0xFF;
        if (frame.length != payloadLen + 7) {
            return false;
        }
        return (frame[3] & 0xFF) == (expectedBoardId & 0xFF)
                && (frame[4] & 0xFF) == PROTOCOL2_BT_ID
                && (frame[5] & 0xFF) == CMD_READ_ACK
                && (frame[6] & 0xFF) == (expectedReg & 0xFF);
    }

    static byte[] extractReadPayload(byte[] frame) {
        if (frame == null || frame.length <= 7) {
            return new byte[0];
        }
        return Arrays.copyOfRange(frame, 7, frame.length);
    }

    static List<DecodedRegister> unpackBlock(ReadBlock block, byte[] payload) {
        List<DecodedRegister> list = new ArrayList<>();
        if (block == null || payload == null || payload.length == 0) {
            return list;
        }
        int offset = 0;
        int reg = block.startReg;
        if (block.regLengths != null && block.regLengths.length > 0) {
            for (int len : block.regLengths) {
                if (offset + len > payload.length) {
                    if (offset < payload.length) {
                        list.add(new DecodedRegister(
                                block.boardId,
                                reg,
                                Arrays.copyOfRange(payload, offset, payload.length)
                        ));
                    }
                    break;
                }
                list.add(new DecodedRegister(
                        block.boardId,
                        reg,
                        Arrays.copyOfRange(payload, offset, offset + len)
                ));
                offset += len;
                reg += Math.max(1, len / 2);
            }
        } else {
            while (offset < payload.length) {
                int len = Math.min(2, payload.length - offset);
                list.add(new DecodedRegister(
                        block.boardId,
                        reg,
                        Arrays.copyOfRange(payload, offset, offset + len)
                ));
                offset += len;
                reg += 1;
            }
        }
        return list;
    }

    static String formatVoltageHeuristic(DecodedRegister reg) {
        if (reg == null) {
            return "—";
        }
        int raw = reg.u16();
        if (raw == 0) {
            return "0 (raw=0)";
        }
        // Ninebot uses 0.01V (e.g. 5420 = 54.20V, 7250 = 72.50V) or 0.1V (e.g. 542 = 54.2V)
        if (raw >= 1000) {
            return String.format(Locale.US, "%.2f V (raw=%d)", raw / 100.0, raw);
        }
        if (raw >= 100) {
            return String.format(Locale.US, "%.1f V (raw=%d)", raw / 10.0, raw);
        }
        return String.format(Locale.US, "raw=%d (0x%04X)", raw, raw);
    }

    static String formatCurrentHeuristic(DecodedRegister reg) {
        if (reg == null) {
            return "—";
        }
        int signed = reg.s16();
        return String.format(Locale.US, "%.2f A (s16=%d)", signed / 100.0, signed);
    }

    static String formatBmsTemps(DecodedRegister reg) {
        if (reg == null) {
            return "—";
        }
        int b0 = reg.byteAt(0);
        int b1 = reg.byteAt(1);
        int t1 = b0 - 20;
        int t2 = b1 - 20;
        return String.format(Locale.US, "%d°C / %d°C (raw=%02X %02X)", t1, t2, b0, b1);
    }

    static String formatSpeedHeuristic(DecodedRegister reg) {
        if (reg == null) {
            return "—";
        }
        int raw = reg.u16();
        // Ninebot speed register is typically 0.001 km/h (e.g. 25000) or 0.1 km/h (e.g. 250) or 0.01 km/h
        if (raw == 0) {
            return "0.0 km/h (raw=0)";
        }
        if (raw >= 1000) {
            return String.format(Locale.US, "%.2f km/h (raw=%d)", raw / 1000.0, raw);
        }
        return String.format(Locale.US, "%.1f km/h? (raw=%d)", raw / 10.0, raw);
    }

    static String formatPowerRaw(DecodedRegister reg) {
        if (reg == null) {
            return "—";
        }
        int signed = reg.s16();
        int unsigned = reg.u16();
        return String.format(Locale.US, "%d W? (s16=%d / u16=%d)", signed, signed, unsigned);
    }

    static String formatSmallBatteryVoltage(DecodedRegister reg) {
        if (reg == null) {
            return "—";
        }
        int raw = reg.u16();
        if (raw >= 1000) {
            return String.format(Locale.US, "%.3f V (raw=%d mV)", raw / 1000.0, raw);
        }
        if (raw >= 100) {
            return String.format(Locale.US, "%.2f V (raw=%d)", raw / 100.0, raw);
        }
        return String.format(Locale.US, "raw=%d", raw);
    }

    static String toHex(byte[] data) {
        if (data == null || data.length == 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) {
            sb.append(String.format(Locale.US, "%02X", b & 0xFF));
        }
        return sb.toString();
    }

    private static int[] repeat(int value, int count) {
        int[] out = new int[count];
        Arrays.fill(out, value);
        return out;
    }
}
