package pbl4.agent.monitoring;

import oshi.SystemInfo;
import oshi.hardware.CentralProcessor;
import oshi.software.os.OSProcess;
import oshi.software.os.OperatingSystem;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import pbl4.agent.model.ProcessData;

public class ProcessMonitorService {

    // Giám sát định kỳ (lưu vào DB): lấy N tiến trình CPU cao nhất HỢP
    // N tiến trình RAM cao nhất. Trước đây chỉ xếp theo CPU nên một tab
    // trình duyệt đang rảnh nhưng ngốn nhiều RAM bị loại khỏi danh sách.
    // Cấu hình bằng biến môi trường AGENT_PROCESS_LIMIT hoặc
    // -Dagent.process.limit=100
    private static final int DEFAULT_PROCESS_LIMIT = 50;
    private static final int MAX_PROCESS_LIMIT = 500;

    // Danh sách đầy đủ theo yêu cầu: khoảng cách giữa 2 lần lấy mẫu
    // để tính CPU tức thời (không phải CPU trung bình từ lúc khởi động).
    private static final long CPU_SAMPLE_INTERVAL_MS = 200;

    // Giới hạn độ dài dòng lệnh gửi lên (dòng lệnh Chrome rất dài).
    private static final int MAX_COMMAND_LINE_LENGTH = 400;

    private final OperatingSystem operatingSystem;
    private final CentralProcessor processor;
    private final int processLimit;

    public ProcessMonitorService() {

        processLimit = readProcessLimit();

        SystemInfo systemInfo =
                new SystemInfo();

        operatingSystem =
                systemInfo.getOperatingSystem();

        processor =
                systemInfo.getHardware()
                        .getProcessor();
    }

    // ==========================================
    // LUỒNG 1: GIÁM SÁT ĐỊNH KỲ (lưu DB)
    // ==========================================

    public List<ProcessData> collectProcessData() {

        List<OSProcess> all =
                operatingSystem.getProcesses(null, null, 0);

        List<OSProcess> candidates = new ArrayList<>();

        for (OSProcess process : all) {

            if (!isKernelThread(process)) {
                candidates.add(process);
            }
        }

        // Hợp của top CPU và top RAM, mỗi tiến trình chỉ xuất hiện một lần.
        Map<Integer, OSProcess> selected = new LinkedHashMap<>();

        candidates.stream()
                .sorted(Comparator
                        .comparingDouble(
                                OSProcess::getProcessCpuLoadCumulative)
                        .reversed())
                .limit(processLimit)
                .forEach(p -> selected.put(p.getProcessID(), p));

        candidates.stream()
                .sorted(Comparator
                        .comparingLong(
                                OSProcess::getResidentSetSize)
                        .reversed())
                .limit(processLimit)
                .forEach(p -> selected.putIfAbsent(
                        p.getProcessID(), p));

        int logicalProcessorCount =
                Math.max(1, processor.getLogicalProcessorCount());

        List<ProcessData> processDataList =
                new ArrayList<>();

        for (OSProcess process : selected.values()) {

            double cpuUsage =
                    process.getProcessCpuLoadCumulative()
                            * 100
                            / logicalProcessorCount;

            if (!Double.isFinite(cpuUsage) || cpuUsage < 0) {
                cpuUsage = 0.0;
            }

            processDataList.add(
                    new ProcessData(
                            process.getProcessID(),
                            process.getName(),
                            cpuUsage,
                            process.getResidentSetSize()
                    )
            );
        }

        return processDataList;
    }

    // ==========================================
    // LUỒNG 2: DANH SÁCH ĐẦY ĐỦ THEO YÊU CẦU
    // ==========================================

    /**
     * Trả về TOÀN BỘ tiến trình (trừ kernel thread) tại thời điểm gọi,
     * kèm PID cha, người dùng, trạng thái, số luồng, thời điểm khởi động
     * và dòng lệnh để phân biệt các tiến trình cùng tên (ví dụ các tab
     * của Chrome). Không lưu vào DB.
     *
     * CPU là mức dùng tức thời trong khoảng lấy mẫu, đơn vị % tổng CPU.
     */
    public synchronized List<Map<String, Object>> collectProcessDetails()
            throws InterruptedException {

        List<OSProcess> first =
                operatingSystem.getProcesses(null, null, 0);

        Map<Integer, OSProcess> prior =
                new HashMap<>(first.size() * 2);

        for (OSProcess process : first) {
            prior.put(process.getProcessID(), process);
        }

        Thread.sleep(CPU_SAMPLE_INTERVAL_MS);

        List<OSProcess> current =
                operatingSystem.getProcesses(null, null, 0);

        int logicalProcessorCount =
                Math.max(1, processor.getLogicalProcessorCount());

        List<Map<String, Object>> result =
                new ArrayList<>(current.size());

        for (OSProcess process : current) {

            if (isKernelThread(process)) {
                continue;
            }

            OSProcess before = prior.get(process.getProcessID());

            double cpuUsage = 0.0;

            if (before != null) {
                cpuUsage =
                        process.getProcessCpuLoadBetweenTicks(before)
                                * 100
                                / logicalProcessorCount;
            }

            if (!Double.isFinite(cpuUsage) || cpuUsage < 0) {
                cpuUsage = 0.0;
            }

            Map<String, Object> item = new LinkedHashMap<>();

            item.put("pid", process.getProcessID());
            item.put("parentPid", process.getParentProcessID());
            item.put("name", process.getName());
            item.put("user", process.getUser());
            item.put(
                    "state",
                    process.getState() == null
                            ? "OTHER"
                            : process.getState().name()
            );
            item.put("cpuUsage", cpuUsage);
            item.put("memoryUsage", process.getResidentSetSize());
            item.put("threads", process.getThreadCount());
            item.put("startTime", process.getStartTime());
            item.put(
                    "commandLine",
                    truncate(process.getCommandLine())
            );

            result.add(item);
        }

        return result;
    }

    /**
     * Kernel thread trên Linux: bản thân là kthreadd (PID 2) hoặc có
     * tiến trình cha là kthreadd. Không thể và không nên kill chúng.
     */
    private static boolean isKernelThread(OSProcess process) {

        return process.getProcessID() == 2
                || process.getParentProcessID() == 2;
    }

    private static String truncate(String text) {

        if (text == null) {
            return "";
        }

        if (text.length() <= MAX_COMMAND_LINE_LENGTH) {
            return text;
        }

        return text.substring(0, MAX_COMMAND_LINE_LENGTH) + "…";
    }

    private static int readProcessLimit() {

        String raw = System.getenv("AGENT_PROCESS_LIMIT");

        if (raw == null || raw.isBlank()) {
            raw = System.getProperty("agent.process.limit");
        }

        if (raw == null || raw.isBlank()) {
            return DEFAULT_PROCESS_LIMIT;
        }

        try {
            int value = Integer.parseInt(raw.trim());

            if (value < 1) {
                return DEFAULT_PROCESS_LIMIT;
            }

            return Math.min(value, MAX_PROCESS_LIMIT);

        } catch (NumberFormatException e) {
            return DEFAULT_PROCESS_LIMIT;
        }
    }
}