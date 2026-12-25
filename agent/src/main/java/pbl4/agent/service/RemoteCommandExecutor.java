package pbl4.agent.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import pbl4.agent.config.AgentConfig;
import pbl4.agent.monitoring.ProcessMonitorService;
import pbl4.agent.model.RemoteCommandData;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

public class RemoteCommandExecutor implements AutoCloseable {

    // Chờ tiến trình tự thoát sau SIGTERM (đủ để ứng dụng kịp lưu),
    // quá thời gian này sẽ chuyển sang SIGKILL.
    private static final long SIGTERM_GRACE_MS = 300;

    // Chờ sau SIGKILL / lệnh kill dự phòng.
    private static final long SIGKILL_WAIT_MS = 2000;

    // Chu kỳ kiểm tra tiến trình đã chết chưa (nhỏ để phản hồi nhanh).
    private static final long CHECK_INTERVAL_MS = 20;

    private static final long POWER_COMMAND_TIMEOUT_SECONDS = 5;

    /*
     * Đường dẫn lệnh shutdown trên Linux.
     * Cần kiểm tra đường dẫn này khi triển khai trên máy khác.
     */
    private static final String SHUTDOWN_PATH =
            "/usr/sbin/shutdown";

    private final ScreenSharingService screenSharingService;

    private final ProcessMonitorService processMonitorService =
            new ProcessMonitorService();

    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * Khởi tạo RemoteCommandExecutor.
     *
     * @param config cấu hình Agent
     */
    public RemoteCommandExecutor(AgentConfig config) {

        if (config == null) {
            throw new IllegalArgumentException(
                    "AgentConfig không được null."
            );
        }

        this.screenSharingService =
                new ScreenSharingService(config);
    }

    /**
     * Thực thi lệnh nhận được từ Server.
     */
    public String execute(RemoteCommandData command)
            throws Exception {

        if (command == null
                || command.getCommandType() == null
                || command.getCommandType().isBlank()) {

            throw new IllegalArgumentException(
                    "Thông tin lệnh không hợp lệ."
            );
        }

        String commandType = command.getCommandType()
                .trim()
                .toUpperCase(Locale.ROOT);

        switch (commandType) {

            case "KILL_PROCESS":
                return killProcess(command.getParameters());

            case "LIST_PROCESSES":
                return listProcesses();

            case "SHUTDOWN":
                return shutdown();

            case "RESTART":
                return restart();

            case "START_SCREEN_SHARING":
                return screenSharingService.startSharing(
                        getSessionCode(command.getParameters())
                );

            case "STOP_SCREEN_SHARING":
                return screenSharingService.stopSharing(
                        getSessionCode(command.getParameters())
                );

            default:
                throw new UnsupportedOperationException(
                        "Loại lệnh chưa được hỗ trợ: "
                                + commandType
                );
        }
    }

    /**
     * Lấy sessionCode từ parameters của lệnh chia sẻ màn hình.
     */
    private String getSessionCode(JsonNode parameters) {

        if (parameters == null || !parameters.isObject()) {
            throw new IllegalArgumentException(
                    "Parameters của lệnh chia sẻ không hợp lệ."
            );
        }

        JsonNode sessionCodeNode =
                parameters.get("sessionCode");

        if (sessionCodeNode == null
                || !sessionCodeNode.isTextual()
                || sessionCodeNode.asText().isBlank()) {

            throw new IllegalArgumentException(
                    "Không tìm thấy sessionCode hợp lệ."
            );
        }

        return sessionCodeNode.asText().trim();
    }

    /**
     * Lấy toàn bộ tiến trình hiện tại, trả về chuỗi JSON (mảng).
     * RemoteCommandScheduler sẽ gửi chuỗi này lên Server qua endpoint
     * riêng, không đưa vào cột result của lệnh.
     */
    private String listProcesses() throws Exception {

        return objectMapper.writeValueAsString(
                processMonitorService.collectProcessDetails()
        );
    }

    /**
     * Kết thúc tiến trình theo từng bước, dừng ngay khi tiến trình đã chết:
     *
     *  1. SIGTERM  - yêu cầu thoát nhẹ nhàng, chờ tối đa SIGTERM_GRACE_MS.
     *  2. SIGKILL  - bắt buộc dừng (không thể bị chặn/bỏ qua).
     *  3. kill -9 qua sudo -n - dự phòng cho tiến trình của người dùng khác.
     *
     * Trước đây chỉ gửi SIGTERM rồi chờ 3 giây: tiến trình nào bỏ qua
     * SIGTERM (trình duyệt, IDE, dịch vụ...) sẽ báo thất bại, tiến trình
     * nào tuân theo thì thành công -> lúc được lúc không.
     */
    private String killProcess(JsonNode parameters)
            throws InterruptedException {

        if (parameters == null || !parameters.isObject()) {
            throw new IllegalArgumentException(
                    "Tham số lệnh không hợp lệ."
            );
        }

        JsonNode pidNode = parameters.get("pid");

        if (pidNode == null
                || !pidNode.isIntegralNumber()
                || !pidNode.canConvertToLong()) {

            throw new IllegalArgumentException(
                    "PID phải là số nguyên hợp lệ."
            );
        }

        long pid = pidNode.longValue();

        // PID 1 (init/systemd) không bao giờ được phép dừng.
        if (pid <= 1) {
            throw new IllegalArgumentException(
                    "PID không hợp lệ hoặc là tiến trình hệ thống."
            );
        }

        long agentPid = ProcessHandle.current().pid();

        if (pid == agentPid) {
            throw new IllegalArgumentException(
                    "Không thể dừng chính Agent."
            );
        }

        Optional<ProcessHandle> processOptional =
                ProcessHandle.of(pid);

        // Tiến trình đã tự thoát trước khi Agent nhận lệnh (danh sách trên
        // giao diện là ảnh chụp cũ vài giây). Mục tiêu "tiến trình không
        // còn chạy" đã đạt nên báo thành công, không báo lỗi.
        if (processOptional.isEmpty()
                || isDead(processOptional.get(), pid)) {

            return "Tiến trình PID " + pid
                    + " không còn hoạt động (đã thoát trước khi nhận lệnh).";
        }

        ProcessHandle process = processOptional.get();

        // ---- Bước 1: SIGTERM ----
        boolean termAccepted;

        try {
            termAccepted = process.destroy();

        } catch (SecurityException e) {
            termAccepted = false;
        }

        if (termAccepted
                && waitUntilDead(process, pid, SIGTERM_GRACE_MS)) {

            return "Đã dừng tiến trình PID " + pid + " (SIGTERM).";
        }

        // ---- Bước 2: SIGKILL ----
        boolean killAccepted;

        try {
            killAccepted = process.destroyForcibly();

        } catch (SecurityException e) {
            killAccepted = false;
        }

        // Nếu hệ điều hành từ chối tín hiệu (EPERM - tiến trình của người
        // dùng khác) thì chờ cũng vô ích, chuyển ngay sang bước 3.
        if (killAccepted
                && waitUntilDead(process, pid, SIGKILL_WAIT_MS)) {

            return "Đã dừng tiến trình PID " + pid + " (SIGKILL).";
        }

        // ---- Bước 3: kill -9 dự phòng (thường cần sudo) ----
        if (isDead(process, pid)) {
            return "Đã dừng tiến trình PID " + pid + ".";
        }

        runExternalKill(
                List.of("/bin/kill", "-KILL", String.valueOf(pid))
        );

        if (waitUntilDead(process, pid, 800)) {
            return "Đã dừng tiến trình PID " + pid + " (kill -9).";
        }

        runExternalKill(
                List.of(
                        "sudo", "-n", "/bin/kill",
                        "-KILL", String.valueOf(pid)
                )
        );

        if (waitUntilDead(process, pid, 1500)) {
            return "Đã dừng tiến trình PID " + pid
                    + " (kill -9 với quyền sudo).";
        }

        throw new IllegalStateException(
                "Không thể dừng tiến trình PID " + pid
                        + ". Agent không đủ quyền (tiến trình của "
                        + "người dùng khác/root) hoặc tiến trình đang "
                        + "kẹt ở trạng thái không thể ngắt (D). "
                        + "Hãy chạy Agent bằng tài khoản phù hợp hoặc "
                        + "cấp quyền sudo -n cho /bin/kill."
        );
    }

    /**
     * Chờ tối đa timeoutMs cho tới khi tiến trình chết.
     * Thoát ngay khi phát hiện tiến trình đã chết.
     */
    private boolean waitUntilDead(
            ProcessHandle process,
            long pid,
            long timeoutMs) throws InterruptedException {

        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;

        while (true) {

            if (isDead(process, pid)) {
                return true;
            }

            if (System.nanoTime() >= deadline) {
                return false;
            }

            Thread.sleep(CHECK_INTERVAL_MS);
        }
    }

    /**
     * Tiến trình coi là đã chết khi không còn sống HOẶC đang ở trạng thái
     * zombie. Zombie là tiến trình đã bị kill nhưng tiến trình cha chưa
     * thu dọn: ProcessHandle.isAlive() vẫn trả true nên trước đây bị
     * báo "vẫn hoạt động" dù đã kill thành công.
     */
    private boolean isDead(ProcessHandle process, long pid) {

        if (!process.isAlive()) {
            return true;
        }

        return isZombie(pid);
    }

    private boolean isZombie(long pid) {

        try {
            String stat = Files.readString(
                    Path.of("/proc/" + pid + "/stat"),
                    StandardCharsets.UTF_8
            );

            // Định dạng: "pid (tên) S ..." - tên có thể chứa khoảng trắng
            // hoặc dấu ngoặc nên lấy dấu ")" CUỐI CÙNG.
            int index = stat.lastIndexOf(')');

            if (index < 0 || index + 2 >= stat.length()) {
                return false;
            }

            char state = stat.charAt(index + 2);

            return state == 'Z' || state == 'X';

        } catch (IOException | RuntimeException e) {
            // /proc/<pid> không đọc được: để isAlive() quyết định.
            return false;
        }
    }

    /**
     * Chạy lệnh kill bên ngoài, không ném lỗi: kết quả cuối cùng
     * được xác minh bằng waitUntilDead().
     */
    private void runExternalKill(List<String> command)
            throws InterruptedException {

        Process external = null;

        try {
            external = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();

            if (!external.waitFor(2, TimeUnit.SECONDS)) {
                external.destroyForcibly();
            }

        } catch (IOException e) {
            // Không có lệnh kill/sudo: bỏ qua, bước sau sẽ báo lỗi.

        } catch (InterruptedException e) {
            if (external != null) {
                external.destroyForcibly();
            }

            throw e;
        }
    }

    /**
     * Yêu cầu hệ điều hành tắt máy Client.
     */
    private String shutdown() throws Exception {

        return executePowerCommand(
                "SHUTDOWN",
                List.of(
                        "sudo",
                        "-n",
                        SHUTDOWN_PATH,
                        "-h",
                        "now"
                )
        );
    }

    /**
     * Yêu cầu hệ điều hành khởi động lại Client.
     */
    private String restart() throws Exception {

        return executePowerCommand(
                "RESTART",
                List.of(
                        "sudo",
                        "-n",
                        SHUTDOWN_PATH,
                        "-r",
                        "now"
                )
        );
    }

    /**
     * Thực thi lệnh nguồn điện trên Linux.
     *
     * sudo -n không yêu cầu nhập mật khẩu tương tác.
     * Nếu không được cấp quyền, lệnh sẽ thất bại.
     *
     * Mã thoát 0 không chứng minh máy đã tắt hoặc
     * khởi động lại hoàn toàn.
     */
    private String executePowerCommand(
            String commandType,
            List<String> command) throws Exception {

        String osName = System.getProperty(
                "os.name",
                ""
        ).toLowerCase(Locale.ROOT);

        if (!osName.contains("linux")) {
            throw new UnsupportedOperationException(
                    commandType + " hiện chỉ hỗ trợ Linux."
            );
        }

        Process process;

        try {
            process = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .start();

        } catch (IOException e) {
            throw new IllegalStateException(
                    "Không thể khởi chạy lệnh "
                            + commandType
                            + ". Hãy kiểm tra đường dẫn shutdown "
                            + "và cấu hình hệ thống.",
                    e
            );
        }

        final boolean finished;

        try {
            finished = process.waitFor(
                    POWER_COMMAND_TIMEOUT_SECONDS,
                    TimeUnit.SECONDS
            );

        } catch (InterruptedException e) {

            process.destroyForcibly();

            Thread.currentThread().interrupt();

            throw e;
        }

        if (!finished) {

            process.destroyForcibly();

            try {
                process.waitFor(1, TimeUnit.SECONDS);

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }

            throw new IllegalStateException(
                    "Lệnh " + commandType
                            + " không kết thúc trong thời gian cho phép. "
                            + "Trạng thái thực tế chưa xác định."
            );
        }

        final String output;

        try (var inputStream = process.getInputStream()) {

            output = new String(
                    inputStream.readAllBytes(),
                    StandardCharsets.UTF_8
            ).trim();
        }

        int exitCode = process.exitValue();

        if (exitCode != 0) {
            throw new IllegalStateException(
                    "Lệnh " + commandType
                            + " thất bại. Mã thoát: "
                            + exitCode
                            + (output.isBlank()
                                    ? ""
                                    : ". Chi tiết: " + output)
            );
        }

        return "Lệnh " + commandType
                + " đã được hệ điều hành chấp nhận. "
                + "Chưa xác minh máy đã hoàn tất thao tác.";
    }

    /**
     * Lấy ScreenSharingService.
     *
     * Có thể sử dụng khi cần kiểm tra trạng thái
     * chia sẻ màn hình từ Agent.
     */
    public ScreenSharingService getScreenSharingService() {
        return screenSharingService;
    }

    /**
     * Giải phóng tài nguyên của Executor: dừng phiên chia sẻ màn hình
     * đang chạy (nếu có) để đóng WebSocket, tiến trình thu màn hình
     * và bộ điều khiển chuột/bàn phím.
     *
     * Được gọi khi Agent bị Server từ chối Credential và phải đăng ký
     * lại: không thể để phiên cũ chạy tiếp với Credential đã mất hiệu lực.
     */
    @Override
    public void close() {

        try {
            if (screenSharingService.isSharing()) {

                String sessionCode =
                        screenSharingService.getCurrentSessionCode();

                if (sessionCode != null && !sessionCode.isBlank()) {

                    screenSharingService.stopSharing(sessionCode);
                }
            }

        } catch (Exception e) {

            String message = e.getMessage();

            System.err.println(
                    "[REMOTE] Không thể dừng chia sẻ màn hình khi đóng "
                            + "Executor: "
                            + (message == null || message.isBlank()
                            ? e.getClass().getSimpleName()
                            : message)
            );
        }
    }
}