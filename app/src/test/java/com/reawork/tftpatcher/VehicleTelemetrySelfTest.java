package com.reawork.tftpatcher;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class VehicleTelemetrySelfTest {
    private static int assertions;

    public static void main(String[] args) throws Exception {
        testReadRequestAndReply();
        testBlockUnpackAndSplit();
        testFullDisDumpBlocksMatchMz3Spec();
        testFormatters();
        testEncryption2RoundTrip();
        testTelemetrySessionLogger();
        System.out.println("VehicleTelemetrySelfTest PASS (" + assertions + " assertions)");
    }

    private static void testReadRequestAndReply() {
        byte[] req = VehicleTelemetryProtocol.buildReadRequest(VehicleTelemetryProtocol.BOARD_DIS, 0x33, 2);
        require(VehicleTelemetryProtocol.toHex(req).equals("5AA5013E01013302"), "exact DIS[0x33] read frame");

        byte[] reqBlock = VehicleTelemetryProtocol.buildReadRequest(VehicleTelemetryProtocol.BOARD_DIS, 0x2F, 32);
        require(VehicleTelemetryProtocol.toHex(reqBlock).equals("5AA5013E01012F20"), "exact DIS[0x2F] 32B block read");

        byte[] reply = new byte[]{
                0x5A, (byte) 0xA5, 0x02,
                0x01, 0x3E, 0x04, 0x33,
                0x2C, 0x15 // 0x152C = 5420 -> 54.20V
        };
        require(VehicleTelemetryProtocol.isReadReply(reply, 0x01, 0x33), "accept valid DIS read ack");
        require(!VehicleTelemetryProtocol.isReadReply(reply, 0x22, 0x33), "reject wrong board id");
        require(!VehicleTelemetryProtocol.isReadReply(reply, 0x01, 0x34), "reject wrong register");
        require(!VehicleTelemetryProtocol.isReadReply(Arrays.copyOf(reply, 8), 0x01, 0x33), "reject truncated frame");
        require(!VehicleTelemetryProtocol.isReadReply(null, 0x01, 0x33), "reject null frame");

        byte[] payload = VehicleTelemetryProtocol.extractReadPayload(reply);
        require(payload.length == 2 && payload[0] == 0x2C && payload[1] == 0x15, "extract payload bytes");

        // Ensure invalid lengths are rejected
        boolean threw = false;
        try {
            VehicleTelemetryProtocol.buildReadRequest(0x01, 0x33, 0);
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        require(threw, "reject 0-byte read");
    }

    private static void testBlockUnpackAndSplit() {
        VehicleTelemetryProtocol.ReadBlock odoBlock = VehicleTelemetryProtocol.LIVE_DIS_BLOCKS.get(3);
        require(odoBlock.startReg == 0x26 && odoBlock.byteLength == 10, "DIS_ODO_26_29 block shape");

        byte[] payload = new byte[]{
                0x01, 0x00,             // 0x26 = 1
                0x02, 0x00,             // 0x27 = 2
                (byte) 0xFF, (byte) 0xFF, // 0x28 = -1 / 65535
                0x40, 0x42, 0x0F, 0x00  // 0x29 = 1,000,000 (u32)
        };
        List<VehicleTelemetryProtocol.DecodedRegister> regs =
                VehicleTelemetryProtocol.unpackBlock(odoBlock, payload);
        require(regs.size() == 4, "unpack 4 registers including 4B u32");
        require(regs.get(0).reg == 0x26 && regs.get(0).u16() == 1, "reg 0x26 value");
        require(regs.get(2).reg == 0x28 && regs.get(2).s16() == -1 && regs.get(2).u16() == 65535, "signed/unsigned 0x28");
        require(regs.get(3).reg == 0x29 && regs.get(3).u32() == 1_000_000L, "u32 0x29 value");

        List<VehicleTelemetryProtocol.ReadBlock> split = odoBlock.splitSingleRegisters();
        require(split.size() == 4, "split into 4 single-register blocks");
        require(split.get(0).startReg == 0x26 && split.get(0).byteLength == 2, "split reg 0x26");
        require(split.get(3).startReg == 0x29 && split.get(3).byteLength == 4, "split reg 0x29 (4B)");
    }

    private static void testFullDisDumpBlocksMatchMz3Spec() {
        int totalRegs = 0;
        for (VehicleTelemetryProtocol.ReadBlock block : VehicleTelemetryProtocol.FULL_DIS_DUMP_BLOCKS) {
            require(block.boardId == VehicleTelemetryProtocol.BOARD_DIS, "DIS dump block uses board 0x01");
            require(block.byteLength >= 2 && block.byteLength <= 18, "DIS dump chunk size safe <= 18B");
            int sumLen = 0;
            for (int len : block.regLengths) {
                sumLen += len;
                totalRegs++;
            }
            require(sumLen == block.byteLength, "regLengths sum equals byteLength for " + block.name);
        }
        // 178 stock MZ3 30 registers + 1 optional 0xFE speed-toggle register = 179
        require(totalRegs == 179, "full DIS dump covers all 178 stock registers + 0xFE (actual=" + totalRegs + ")");

        // Ensure TFT probe never touches 0xE3 (which toggles SoftAP mode)
        for (VehicleTelemetryProtocol.ReadBlock probe : VehicleTelemetryProtocol.SECONDARY_BOARD_PROBES) {
            if (probe.boardId == VehicleTelemetryProtocol.BOARD_TFT) {
                require(probe.startReg != 0xE3 && probe.startReg != 0xEB && probe.startReg != 0xEF,
                        "TFT probe must never touch Wi-Fi SoftAP trigger registers");
            }
        }
    }

    private static void testFormatters() {
        VehicleTelemetryProtocol.DecodedRegister volt =
                new VehicleTelemetryProtocol.DecodedRegister(0x01, 0x33, new byte[]{0x2C, 0x15}); // 5420
        require(VehicleTelemetryProtocol.formatVoltageHeuristic(volt).contains("54.20 V"), "format 0.01V");

        VehicleTelemetryProtocol.DecodedRegister curr =
                new VehicleTelemetryProtocol.DecodedRegister(0x01, 0x34, new byte[]{(byte) 0x38, (byte) 0xFF}); // -200 -> -2.00A
        require(VehicleTelemetryProtocol.formatCurrentHeuristic(curr).contains("-2.00 A"), "format signed current");

        VehicleTelemetryProtocol.DecodedRegister temp =
                new VehicleTelemetryProtocol.DecodedRegister(0x01, 0x35, new byte[]{45, 48}); // 25C, 28C
        require(VehicleTelemetryProtocol.formatBmsTemps(temp).contains("25°C / 28°C"), "format BMS temps");

        VehicleTelemetryProtocol.DecodedRegister speed =
                new VehicleTelemetryProtocol.DecodedRegister(0x01, 0xB6, new byte[]{(byte) 0xA8, 0x61}); // 25000 -> 25.00 km/h
        require(VehicleTelemetryProtocol.formatSpeedHeuristic(speed).contains("25.00 km/h"), "format speed");
    }

    private static void testEncryption2RoundTrip() throws Exception {
        NinebotEncryption2 codec = new NinebotEncryption2("4LDB2501A00001");
        codec.establish(
                new byte[]{0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15},
                new byte[]{15, 14, 13, 12, 11, 10, 9, 8, 7, 6, 5, 4, 3, 2, 1, 0}
        );
        byte[] req = VehicleTelemetryProtocol.buildReadRequest(0x01, 0xB0, 14);
        byte[] wire = codec.encryptFrame(5, req);
        NinebotEncryption2.DecryptedFrame dec = codec.decryptFrame(wire);
        require(dec.valid && dec.counter == 5 && Arrays.equals(dec.plain, req), "Encryption2 read request roundtrip");
    }

    private static void testTelemetrySessionLogger() throws Exception {
        File tmp = Files.createTempFile("ninebot_telem_test_", ".jsonl").toFile();
        try {
            TelemetrySessionLogger logger = new TelemetrySessionLogger(tmp, "4LDB_TEST");
            logger.logSessionStart("2.8.4", "Mz3 30闪骑", "4LDB", "****0001", "MZ3 30", 247);

            byte[] tx = VehicleTelemetryProtocol.buildReadRequest(0x01, 0x33, 2);
            byte[] rx = new byte[]{0x5A, (byte) 0xA5, 0x02, 0x01, 0x3E, 0x04, 0x33, 0x2C, 0x15};
            VehicleTelemetryProtocol.RegisterReadResult okRes = new VehicleTelemetryProtocol.RegisterReadResult(
                    0x01, 0x33, 2, "DIS_33", tx, rx, new byte[]{0x2C, 0x15}, 34L, 10, 11, null
            );
            logger.logRegisterRead("live", okRes);

            VehicleTelemetryProtocol.RegisterReadResult failRes = new VehicleTelemetryProtocol.RegisterReadResult(
                    0x20, 0x10, 14, "ESC_SN", VehicleTelemetryProtocol.buildReadRequest(0x20, 0x10, 14),
                    null, null, 650L, 12, 0, "Timeout \"quote\" \\ test"
            );
            logger.logRegisterRead("probe", failRes);
            logger.logUnmatchedFrame(13, new byte[]{0x5A, (byte) 0xA5, 0x00, 0x01, 0x3E, 0x05, 0x33});

            Map<Integer, VehicleTelemetryProtocol.DecodedRegister> cycle1 = new LinkedHashMap<>();
            cycle1.put(0x33, new VehicleTelemetryProtocol.DecodedRegister(0x01, 0x33, new byte[]{0x2C, 0x15}));
            cycle1.put(0xB6, new VehicleTelemetryProtocol.DecodedRegister(0x01, 0xB6, new byte[]{0x00, 0x00}));
            List<String> diff1 = logger.logLiveCycle(cycle1, 120L);
            require(diff1.isEmpty(), "first cycle has no diff");

            Map<Integer, VehicleTelemetryProtocol.DecodedRegister> cycle2 = new LinkedHashMap<>();
            cycle2.put(0x33, new VehicleTelemetryProtocol.DecodedRegister(0x01, 0x33, new byte[]{0x20, 0x15}));
            cycle2.put(0xB6, new VehicleTelemetryProtocol.DecodedRegister(0x01, 0xB6, new byte[]{(byte) 0xA8, 0x61}));
            List<String> diff2 = logger.logLiveCycle(cycle2, 118L);
            require(diff2.size() == 2, "second cycle tracks both changed registers");

            logger.logMarker("急加速", "实测表显 \"35 km/h\"");
            logger.logFullDumpStart("test");
            logger.logFullDumpRegister(0x01, cycle2.get(0x33));
            logger.logFullDumpEnd(1, 1, Arrays.asList(0x01), 400L);

            TelemetrySessionLogger.Stats stats = logger.getStats();
            require(stats.totalReads == 2 && stats.okReads == 1 && stats.failReads == 1, "read counters accurate");
            require(stats.liveCycles == 2 && stats.markerCount == 1 && stats.fullDumpCount == 1, "cycle/marker/dump counters");
            require(stats.unmatchedFrameCount == 1, "unmatched frame count");
            require(stats.changedLiveDisRegs.size() == 2, "changed DIS registers tracked");

            ByteArrayOutputStream exported = new ByteArrayOutputStream();
            long copied = logger.copyLogTo(exported);
            logger.close();

            String content = new String(exported.toByteArray(), StandardCharsets.UTF_8);
            require(copied > 0 && copied == exported.size(), "export stream copied full file");
            String[] lines = content.trim().split("\n");
            require(lines.length == 10, "exact 10 JSONL lines written (actual=" + lines.length + ")");
            for (String line : lines) {
                require(line.startsWith("{\"seq\":") && line.endsWith("}"), "each line is valid JSON object envelope");
            }
            require(content.contains("\\\"quote\\\" \\\\ test"), "JSON escaping works");
            require(content.contains("\"tag\":\"急加速\""), "UTF-8 Chinese marker written cleanly");
            require(logger.buildSummaryText().contains("0x33("), "summary lists changed register names");
        } finally {
            tmp.delete();
        }
    }

    private static void require(boolean condition, String label) {
        assertions++;
        if (!condition) {
            throw new AssertionError("FAILED: " + label);
        }
    }
}
