package pbl4.agent.client;

import pbl4.agent.config.AgentConfig;
import pbl4.agent.model.DiskData;
import pbl4.agent.model.MonitoringData;
import pbl4.agent.model.RemoteCommandData;
import pbl4.agent.model.NetworkData;
import pbl4.agent.model.ProcessData;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public class ServerClient {

    private static final String AGENT_CREDENTIAL_HEADER =
            "X-Agent-Credential";

    private static final Duration CONNECT_TIMEOUT =
            Duration.ofSeconds(5);

    private static final Duration REQUEST_TIMEOUT =
            Duration.ofSeconds(10);

    private static final Duration MONITORING_TIMEOUT =
            Duration.ofSeconds(15);

    // Số lần liên tiếp Server trả 401 thì coi Credential đã bị từ chối.
    // Dùng ngưỡng > 1 để một phản hồi lỗi thoáng qua không làm Agent
    // xóa Credential và đăng ký lại.
    private static final int REJECTION_THRESHOLD = 3;

    /**
     * Được gọi (đúng một lần) khi Server liên tục từ chối Credential
     * của Agent (HTTP 401): Credential bị thu hồi, vô hiệu hóa, hết hạn
     * hoặc Agent không còn tồn tại trên Server.
     *
     * Hàm được gọi trên luồng đang gửi request nên KHÔNG được chặn
     * lâu bên trong; hãy chuyển việc xử lý sang luồng khác.
     */
    @FunctionalInterface
    public interface CredentialRejectedListener {
        void onCredentialRejected();
    }

    private final AgentConfig config;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;

    private final AtomicInteger consecutiveRejections =
            new AtomicInteger(0);

    private final AtomicBoolean rejectionReported =
            new AtomicBoolean(false);

    private volatile CredentialRejectedListener credentialRejectedListener;

    // ==========================================
    // CHU KỲ DO SERVER CẤU HÌNH
    // Giá trị mặc định dùng cho tới khi nhận được heartbeat đầu tiên,
    // và khi Server cũ không gửi header.
    // ==========================================
    private static final int DEFAULT_COLLECTION_INTERVAL_SECONDS = 10;
    private static final int DEFAULT_HEARTBEAT_INTERVAL_SECONDS = 5;
    private static final int MAX_COLLECTION_INTERVAL_SECONDS = 3600;
    private static final int MAX_HEARTBEAT_INTERVAL_SECONDS = 600;

    private volatile int collectionIntervalSeconds =
            DEFAULT_COLLECTION_INTERVAL_SECONDS;
    private volatile int heartbeatIntervalSeconds =
            DEFAULT_HEARTBEAT_INTERVAL_SECONDS;

    public ServerClient(AgentConfig config) {

        if (config == null) {
            throw new IllegalArgumentException(
                    "AgentConfig không được null."
            );
        }

        if (config.getServerUrl() == null
                || config.getServerUrl().isBlank()) {
            throw new IllegalArgumentException(
                    "Server URL không được để trống."
            );
        }

        if (config.getAgentId() == null
                || config.getAgentId().isBlank()) {
            throw new IllegalArgumentException(
                    "Agent ID không được để trống."
            );
        }

        if (config.getCredential() == null
                || config.getCredential().isBlank()) {
            throw new IllegalArgumentException(
                    "Agent Credential không được để trống."
            );
        }

        this.config = config;

        // Ép HTTP/1.1: HttpClient mặc định thử nâng cấp lên HTTP/2 (h2c) trên
        // kết nối không mã hóa; với Tomcat/Spring Boot mặc định, các request
        // POST có thân lớn (danh sách tiến trình) có thể bị ngắt giữa chừng.
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(CONNECT_TIMEOUT)
                .build();

        this.objectMapper = new ObjectMapper();

        this.objectMapper.configure(
                DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                false
        );
    }

    // ==========================================
    // BUILD API URL
    // ==========================================

    private String buildUrl(String path) {

        String baseUrl = config.getServerUrl().trim();

        while (baseUrl.endsWith("/")) {
            baseUrl = baseUrl.substring(
                    0,
                    baseUrl.length() - 1
            );
        }

        if (path == null || path.isBlank()) {
            return baseUrl;
        }

        String normalizedPath = path.startsWith("/")
                ? path
                : "/" + path;

        return baseUrl + normalizedPath;
    }

    // ==========================================
    // CHECK HTTP SUCCESS
    // ==========================================

    private boolean isSuccessful(int statusCode) {
        return statusCode >= 200 && statusCode < 300;
    }

    // ==========================================
    // THEO DÕI VIỆC SERVER TỪ CHỐI CREDENTIAL
    // ==========================================

    public void setCredentialRejectedListener(
            CredentialRejectedListener listener) {

        this.credentialRejectedListener = listener;
    }

    /**
     * Ghi nhận mã trạng thái của mọi request có gắn Credential.
     *
     *  - 401        : Server từ chối Credential -> tăng bộ đếm
     *  - dưới 500   : Server đã xử lý và không từ chối -> đặt lại bộ đếm
     *  - 5xx        : lỗi phía Server, không kết luận gì -> giữ nguyên
     *
     * Lỗi mạng (Server tắt, mất kết nối) không đi qua hàm này nên
     * không bao giờ bị tính là Credential bị từ chối.
     */
    private void trackAuthStatus(int statusCode) {

        if (statusCode == 401) {

            int count = consecutiveRejections.incrementAndGet();

            System.err.println(
                    "[AGENT] Server từ chối Credential (HTTP 401), "
                            + "lần " + count + "/" + REJECTION_THRESHOLD
                            + "."
            );

            if (count >= REJECTION_THRESHOLD
                    && rejectionReported.compareAndSet(false, true)) {

                notifyCredentialRejected();
            }

        } else if (statusCode < 500) {

            consecutiveRejections.set(0);
        }
    }

    private void notifyCredentialRejected() {

        CredentialRejectedListener listener =
                credentialRejectedListener;

        if (listener == null) {
            return;
        }

        try {
            listener.onCredentialRejected();

        } catch (Exception e) {
            System.err.println(
                    "[AGENT] Lỗi khi xử lý Credential bị từ chối: "
                            + safeMessage(e)
            );
        }
    }

    // ==========================================
    // CREATE COMMON REQUEST BUILDER
    // ==========================================

    private HttpRequest.Builder createRequest(
            String url,
            Duration timeout) {

        return HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(timeout)
                .header(
                        AGENT_CREDENTIAL_HEADER,
                        config.getCredential()
                )
                .header("Accept", "application/json");
    }

    // ==========================================
    // CHU KỲ HIỆN TẠI (theo cấu hình của Server)
    // ==========================================
    public int getCollectionIntervalSeconds() {
        return collectionIntervalSeconds;
    }

    public int getHeartbeatIntervalSeconds() {
        return heartbeatIntervalSeconds;
    }

    /**
     * Đọc chu kỳ Server gửi kèm trong phản hồi heartbeat.
     * Giá trị thiếu hoặc không hợp lệ thì giữ nguyên giá trị hiện tại.
     */
    private void applyServerIntervals(HttpResponse<?> response) {

        int collection = readIntervalHeader(
                response,
                "X-Collection-Interval-Seconds",
                MAX_COLLECTION_INTERVAL_SECONDS
        );

        if (collection > 0 && collection != collectionIntervalSeconds) {
            System.out.println(
                    "[AGENT] Chu kỳ thu thập dữ liệu: "
                            + collectionIntervalSeconds + "s -> "
                            + collection + "s"
            );
            collectionIntervalSeconds = collection;
        }

        int heartbeat = readIntervalHeader(
                response,
                "X-Heartbeat-Interval-Seconds",
                MAX_HEARTBEAT_INTERVAL_SECONDS
        );

        if (heartbeat > 0 && heartbeat != heartbeatIntervalSeconds) {
            System.out.println(
                    "[AGENT] Chu kỳ Heartbeat: "
                            + heartbeatIntervalSeconds + "s -> "
                            + heartbeat + "s"
            );
            heartbeatIntervalSeconds = heartbeat;
        }
    }

    // Trả về -1 nếu header thiếu hoặc nằm ngoài khoảng cho phép.
    private int readIntervalHeader(
            HttpResponse<?> response,
            String headerName,
            int max) {

        try {
            String raw = response.headers()
                    .firstValue(headerName)
                    .orElse(null);

            if (raw == null || raw.isBlank()) {
                return -1;
            }

            int value = Integer.parseInt(raw.trim());

            return (value >= 1 && value <= max) ? value : -1;

        } catch (NumberFormatException e) {
            return -1;
        }
    }

    // ==========================================
    // SEND HEARTBEAT
    // ==========================================

    public boolean sendHeartbeat() {

        String url = buildUrl(
                "/api/client-agents/"
                        + config.getAgentId()
                        + "/heartbeat"
        );

        try {
            HttpRequest request = createRequest(
                    url,
                    REQUEST_TIMEOUT
            )
                    .POST(
                            HttpRequest.BodyPublishers.noBody()
                    )
                    .build();

            HttpResponse<String> response = httpClient.send(
                    request,
                    HttpResponse.BodyHandlers.ofString(
                            StandardCharsets.UTF_8
                    )
            );

            trackAuthStatus(response.statusCode());

            if (!isSuccessful(response.statusCode())) {
                System.err.println(
                        "[AGENT] Heartbeat thất bại. HTTP "
                                + response.statusCode()
                );

                return false;
            }

            applyServerIntervals(response);

            return true;

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();

            System.err.println(
                    "[AGENT] Heartbeat bị gián đoạn."
            );

            return false;

        } catch (IOException e) {
            System.err.println(
                    "[AGENT] Lỗi I/O khi gửi heartbeat: "
                            + safeMessage(e)
            );

            return false;

        } catch (Exception e) {
            System.err.println(
                    "[AGENT] Không thể gửi heartbeat: "
                            + safeMessage(e)
            );

            return false;
        }
    }

    // ==========================================
    // SEND MONITORING DATA
    // ==========================================

    public boolean sendMonitoringData(
            MonitoringData monitoringData) {

        if (monitoringData == null) {
            System.err.println(
                    "[AGENT] MonitoringData không được null."
            );

            return false;
        }

        String url = buildUrl(
                "/api/monitoring/"
                        + config.getAgentId()
        );

        try {
            String json = buildMonitoringJson(
                    monitoringData
            );

            HttpRequest request = createRequest(
                    url,
                    MONITORING_TIMEOUT
            )
                    .header(
                            "Content-Type",
                            "application/json; charset=UTF-8"
                    )
                    .POST(
                            HttpRequest.BodyPublishers.ofString(
                                    json,
                                    StandardCharsets.UTF_8
                            )
                    )
                    .build();

            HttpResponse<String> response = httpClient.send(
                    request,
                    HttpResponse.BodyHandlers.ofString(
                            StandardCharsets.UTF_8
                    )
            );

            trackAuthStatus(response.statusCode());

            if (!isSuccessful(response.statusCode())) {
                System.err.println(
                        "[AGENT] Gửi Monitoring Data thất bại. HTTP "
                                + response.statusCode()
                                + describeBody(response.body())
                );

                return false;
            }

            return true;

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();

            System.err.println(
                    "[AGENT] Gửi Monitoring Data bị gián đoạn."
            );

            return false;

        } catch (IOException e) {
            System.err.println(
                    "[AGENT] Lỗi I/O khi gửi Monitoring Data: "
                            + safeMessage(e)
            );

            return false;

        } catch (Exception e) {
            System.err.println(
                    "[AGENT] Không thể gửi Monitoring Data: "
                            + safeMessage(e)
            );

            return false;
        }
    }

    // ==========================================
    // GET PENDING REMOTE COMMANDS
    // ==========================================

    /**
     * Lấy danh sách lệnh đang chờ từ Server.
     *
     * IOException được chuyển thành UncheckedIOException.
     * InterruptedException được giữ nguyên trạng thái
     * interrupt và chuyển thành CancellationException.
     *
     * Khi xảy ra lỗi, không trả danh sách rỗng giả tạo.
     */
    public List<RemoteCommandData> getPendingCommands() {

        String url = buildUrl(
                "/api/remote/commands/agent/"
                        + config.getAgentId()
                        + "/pending"
        );

        try {
            HttpRequest request = createRequest(
                    url,
                    REQUEST_TIMEOUT
            )
                    .POST(
                            HttpRequest.BodyPublishers.noBody()
                    )
                    .build();

            HttpResponse<String> response = httpClient.send(
                    request,
                    HttpResponse.BodyHandlers.ofString(
                            StandardCharsets.UTF_8
                    )
            );

            trackAuthStatus(response.statusCode());

            if (!isSuccessful(response.statusCode())) {
                throw new IOException(
                        "Lấy lệnh thất bại. HTTP "
                                + response.statusCode()
                );
            }

            String responseBody = response.body();

            if (responseBody == null
                    || responseBody.isBlank()) {
                return new ArrayList<>();
            }

            List<RemoteCommandData> commands;

            try {
                commands = objectMapper.readValue(
                        responseBody,
                        new TypeReference<List<RemoteCommandData>>() {}
                );

            } catch (Exception e) {
                throw new IOException(
                        "Không thể phân tích danh sách lệnh từ Server.",
                        e
                );
            }

            if (commands == null) {
                throw new IOException(
                        "Server trả về danh sách lệnh không hợp lệ."
                );
            }

            // Polling mỗi giây: chỉ ghi log khi thực sự có lệnh.
            if (!commands.isEmpty()) {
                System.out.println(
                        "[REMOTE] Đã nhận "
                                + commands.size()
                                + " lệnh từ Server."
                );
            }

            return commands;

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();

            throw new CancellationException(
                    "Yêu cầu lấy lệnh từ Server bị gián đoạn."
            );

        } catch (IOException e) {
            throw new UncheckedIOException(
                    "Không thể lấy lệnh từ Server.",
                    e
            );
        }
    }

    // ==========================================
    // MARK COMMAND AS RUNNING
    // ==========================================

    public boolean markCommandRunning(Long commandId) {

        if (!isValidCommandId(commandId)) {
            System.err.println(
                    "[REMOTE] Command ID không hợp lệ."
            );

            return false;
        }

        String url = buildUrl(
                "/api/remote/commands/agent/"
                        + config.getAgentId()
                        + "/"
                        + commandId
                        + "/running"
        );

        return sendAgentPost(
                url,
                null,
                "Chuyển lệnh sang RUNNING"
        );
    }

    // ==========================================
    // REPORT COMMAND RESULT
    // ==========================================

    public boolean reportCommandResult(
            Long commandId,
            boolean success,
            String result,
            String errorMessage) {

        if (!isValidCommandId(commandId)) {
            System.err.println(
                    "[REMOTE] Command ID không hợp lệ."
            );

            return false;
        }

        String url = buildUrl(
                "/api/remote/commands/agent/"
                        + config.getAgentId()
                        + "/"
                        + commandId
                        + "/result"
        );

        try {
            Map<String, Object> body =
                    new LinkedHashMap<>();

            body.put("success", success);
            body.put(
                    "result",
                    result == null ? "" : result
            );
            body.put(
                    "errorMessage",
                    errorMessage == null ? "" : errorMessage
            );

            String json = objectMapper.writeValueAsString(
                    body
            );

            return sendAgentPost(
                    url,
                    json,
                    "Gửi kết quả lệnh"
            );

        } catch (Exception e) {
            System.err.println(
                    "[REMOTE] Không thể tạo JSON kết quả lệnh: "
                            + safeMessage(e)
            );

            return false;
        }
    }

    // ==========================================
    // UPLOAD PROCESS LIST (lệnh LIST_PROCESSES)
    // ==========================================

    /**
     * Gửi danh sách tiến trình đầy đủ (JSON mảng) cho lệnh LIST_PROCESSES.
     * Server giữ tạm trong bộ nhớ vài phút, không lưu vào DB.
     */
    public boolean uploadProcessList(Long commandId, String json) {

        if (!isValidCommandId(commandId)
                || json == null
                || json.isBlank()) {

            return false;
        }

        String url = buildUrl(
                "/api/remote/commands/agent/"
                        + config.getAgentId()
                        + "/"
                        + commandId
                        + "/processes"
        );

        return sendAgentPost(
                url,
                json,
                "Gửi danh sách tiến trình"
        );
    }

    // ==========================================
    // VALIDATE COMMAND ID
    // ==========================================

    private boolean isValidCommandId(Long commandId) {
        return commandId != null && commandId > 0;
    }

    // ==========================================
    // COMMON AGENT POST REQUEST
    // ==========================================

    private boolean sendAgentPost(
            String url,
            String jsonBody,
            String operation) {

        try {
            HttpRequest.Builder builder = createRequest(
                    url,
                    REQUEST_TIMEOUT
            );

            if (jsonBody == null) {
                builder.POST(
                        HttpRequest.BodyPublishers.noBody()
                );

            } else {
                builder.header(
                        "Content-Type",
                        "application/json; charset=UTF-8"
                );

                builder.POST(
                        HttpRequest.BodyPublishers.ofString(
                                jsonBody,
                                StandardCharsets.UTF_8
                        )
                );
            }

            HttpResponse<String> response = httpClient.send(
                    builder.build(),
                    HttpResponse.BodyHandlers.ofString(
                            StandardCharsets.UTF_8
                    )
            );

            trackAuthStatus(response.statusCode());

            if (!isSuccessful(response.statusCode())) {

                // Ghi rõ lý do Server từ chối (message trong body) để
                // biết ngay vì sao không gửi được, thay vì chỉ thấy mã HTTP.
                String body = response.body();

                if (body != null && body.length() > 300) {
                    body = body.substring(0, 300) + "…";
                }

                System.err.println(
                        "[REMOTE] "
                                + operation
                                + " thất bại. HTTP "
                                + response.statusCode()
                                + (body == null || body.isBlank()
                                ? ""
                                : ". Phản hồi: " + body)
                );

                return false;
            }

            return true;

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();

            System.err.println(
                    "[REMOTE] "
                            + operation
                            + " bị gián đoạn."
            );

            return false;

        } catch (IOException e) {
            System.err.println(
                    "[REMOTE] Lỗi I/O khi "
                            + operation
                            + ": "
                            + safeMessage(e)
            );

            return false;

        } catch (Exception e) {
            System.err.println(
                    "[REMOTE] "
                            + operation
                            + " thất bại: "
                            + safeMessage(e)
            );

            return false;
        }
    }

    // ==========================================
    // BUILD MONITORING JSON
    // ==========================================

    private String buildMonitoringJson(
            MonitoringData data) {

        try {
            Map<String, Object> payload =
                    new LinkedHashMap<>();

            payload.put("agentId", data.getAgentId());

            payload.put(
                    "collectedAt",
                    data.getCollectedAt() == null
                            ? null
                            : data.getCollectedAt().toString()
            );

            payload.put("cpuUsage", data.getCpuUsage());
            payload.put(
                    "loadAverage1m",
                    data.getLoadAverage1m()
            );

            payload.put("memoryUsage", data.getMemoryUsage());
            payload.put("totalMemory", data.getTotalMemory());
            payload.put("usedMemory", data.getUsedMemory());

            payload.put(
                    "availableMemory",
                    data.getAvailableMemory()
            );

            payload.put("diskUsage", data.getDiskUsage());
            payload.put("totalDisk", data.getTotalDisk());
            payload.put("usedDisk", data.getUsedDisk());

            payload.put(
                    "availableDisk",
                    data.getAvailableDisk()
            );

            payload.put(
                    "diskData",
                    buildDiskPayload(
                            data.getDiskDataList()
                    )
            );

            payload.put(
                    "networkData",
                    buildNetworkPayload(
                            data.getNetworkDataList()
                    )
            );

            payload.put(
                    "processData",
                    buildProcessPayload(
                            data.getProcessDataList()
                    )
            );

            return objectMapper.writeValueAsString(payload);

        } catch (Exception e) {
            throw new IllegalArgumentException(
                    "Không thể tạo JSON Monitoring Data.",
                    e
            );
        }
    }

    // ==========================================
    // DISK JSON
    // ==========================================

    // Giới hạn cột trong database (disk_info)
    private static final int MAX_DEVICE_NAME_LENGTH = 50;
    private static final int MAX_MOUNT_POINT_LENGTH = 100;

    /**
     * Server bắt buộc mỗi ổ đĩa phải có tên thiết bị và mount point,
     * dung lượng hợp lệ, không trùng nhau. Dữ liệu từ OSHI đôi khi
     * không đáp ứng, nên làm sạch tại đây để một ổ đĩa lạ không
     * làm hỏng cả lần gửi.
     */
    private List<Map<String, Object>> buildDiskPayload(
            List<DiskData> disks) {

        List<Map<String, Object>> result =
                new ArrayList<>();

        if (disks == null) {
            return result;
        }

        java.util.Set<String> seen = new java.util.HashSet<>();

        for (DiskData disk : disks) {

            if (disk == null || disk.getTotalSpace() <= 0) {
                continue;
            }

            String mountPoint = disk.getMountPoint() == null
                    ? ""
                    : disk.getMountPoint().trim();

            if (mountPoint.isEmpty()) {
                continue;
            }

            String name = disk.getName() == null
                    ? ""
                    : disk.getName().trim();

            // Không có tên thiết bị thì dùng mount point thay thế
            if (name.isEmpty()) {
                name = mountPoint;
            }

            if (name.length() > MAX_DEVICE_NAME_LENGTH) {
                name = name.substring(0, MAX_DEVICE_NAME_LENGTH);
            }

            if (mountPoint.length() > MAX_MOUNT_POINT_LENGTH) {
                mountPoint = mountPoint.substring(
                        0,
                        MAX_MOUNT_POINT_LENGTH
                );
            }

            // Server từ chối nếu trùng (tên thiết bị + mount point)
            if (!seen.add(name + "\0" + mountPoint)) {
                continue;
            }

            long total = disk.getTotalSpace();

            long used = Math.min(
                    Math.max(0L, disk.getUsedSpace()),
                    total
            );

            long usable = Math.min(
                    Math.max(0L, disk.getUsableSpace()),
                    total
            );

            double percent = disk.getUsagePercent();

            if (!Double.isFinite(percent)) {
                percent = 0.0;
            }

            percent = Math.min(100.0, Math.max(0.0, percent));

            Map<String, Object> item =
                    new LinkedHashMap<>();

            item.put("name", name);
            item.put("mountPoint", mountPoint);
            item.put("totalSpace", total);
            item.put("usedSpace", used);
            item.put("usableSpace", usable);
            item.put("usagePercent", percent);

            result.add(item);
        }

        return result;
    }

    // ==========================================
    // NETWORK JSON
    // ==========================================

    private List<Map<String, Object>> buildNetworkPayload(
            List<NetworkData> networks) {

        List<Map<String, Object>> result =
                new ArrayList<>();

        if (networks == null) {
            return result;
        }

        for (NetworkData network : networks) {

            if (network == null) {
                continue;
            }

            Map<String, Object> item =
                    new LinkedHashMap<>();

            item.put(
                    "interfaceName",
                    network.getInterfaceName()
            );

            item.put(
                    "displayName",
                    network.getDisplayName()
            );

            item.put(
                    "bytesReceived",
                    network.getBytesReceived()
            );

            item.put(
                    "bytesSent",
                    network.getBytesSent()
            );

            result.add(item);
        }

        return result;
    }

    // ==========================================
    // PROCESS JSON
    // ==========================================

    private List<Map<String, Object>> buildProcessPayload(
            List<ProcessData> processes) {

        List<Map<String, Object>> result =
                new ArrayList<>();

        if (processes == null) {
            return result;
        }

        for (ProcessData process : processes) {

            if (process == null) {
                continue;
            }

            Map<String, Object> item =
                    new LinkedHashMap<>();

            item.put(
                    "processId",
                    process.getProcessId()
            );

            item.put(
                    "processName",
                    process.getProcessName()
            );

            item.put(
                    "cpuUsage",
                    process.getCpuUsage()
            );

            item.put(
                    "memoryUsage",
                    process.getMemoryUsage()
            );

            result.add(item);
        }

        return result;
    }

    // ==========================================
    // LÝ DO LỖI TỪ SERVER
    // ==========================================

    private String describeBody(String body) {

        if (body == null || body.isBlank()) {
            return "";
        }

        String text = body.trim();

        if (text.length() > 200) {
            text = text.substring(0, 200);
        }

        return " - " + text;
    }

    // ==========================================
    // SAFE ERROR MESSAGE
    // ==========================================

    private String safeMessage(Exception e) {

        String message = e.getMessage();

        if (message == null || message.isBlank()) {
            return e.getClass().getSimpleName();
        }

        return message;
    }
}