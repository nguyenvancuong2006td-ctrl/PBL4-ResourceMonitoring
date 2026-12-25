package pbl4.agent.scheduler;

import pbl4.agent.client.ServerClient;
import pbl4.agent.model.RemoteCommandData;
import pbl4.agent.service.RemoteCommandExecutor;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public class RemoteCommandScheduler implements AutoCloseable {

    // Polling nhanh: độ trễ nhận lệnh trung bình chỉ ~0,5 giây
    // (trước đây 5 giây -> trung bình 2,5 giây, tối đa 5 giây).
    private static final long INITIAL_DELAY_MS = 1000;
    private static final long POLLING_INTERVAL_MS = 1000;

    // Số lần thử lại khi gọi Server (lỗi mạng thoáng qua)
    private static final int HTTP_RETRY_ATTEMPTS = 3;
    private static final long HTTP_RETRY_DELAY_MS = 200;

    private final ServerClient serverClient;
    private final RemoteCommandExecutor commandExecutor;

    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(
                        runnable,
                        "remote-command-scheduler"
                );

                thread.setDaemon(true);

                return thread;
            });

    /*
     * Lệnh KILL_PROCESS chạy song song, độc lập: không phải chờ
     * lệnh khác và không chặn vòng polling.
     */
    private final ExecutorService killWorker =
            Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(
                        runnable,
                        "remote-command-kill"
                );

                thread.setDaemon(true);

                return thread;
            });

    /*
     * Các lệnh còn lại (Shutdown, Restart, chia sẻ màn hình)
     * chạy lần lượt theo thứ tự nhận để tránh chạy chồng chéo.
     */
    private final ExecutorService serialWorker =
            Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(
                        runnable,
                        "remote-command-worker"
                );

                thread.setDaemon(true);

                return thread;
            });

    /*
     * Ngăn nhiều lần polling chạy đồng thời.
     */
    private final AtomicBoolean polling =
            new AtomicBoolean(false);

    /*
     * Bảo đảm start() chỉ đăng ký tác vụ polling một lần.
     */
    private final AtomicBoolean started =
            new AtomicBoolean(false);

    /*
     * Đánh dấu các lệnh đã được Server xác nhận RUNNING
     * trong vòng đời của Agent hiện tại.
     *
     * Không tự động thực thi lại các lệnh này nếu việc
     * báo kết quả về Server gặp lỗi.
     *
     * Đây là bộ nhớ tạm, không chống trùng qua lần
     * khởi động lại Agent.
     */
    private final Set<Long> processingCommands =
            ConcurrentHashMap.newKeySet();

    public RemoteCommandScheduler(
            ServerClient serverClient,
            RemoteCommandExecutor commandExecutor) {

        if (serverClient == null) {
            throw new IllegalArgumentException(
                    "ServerClient không được null."
            );
        }

        if (commandExecutor == null) {
            throw new IllegalArgumentException(
                    "RemoteCommandExecutor không được null."
            );
        }

        this.serverClient = serverClient;
        this.commandExecutor = commandExecutor;
    }

    /**
     * Khởi động quá trình lấy lệnh từ Server.
     */
    public void start() {

        if (scheduler.isShutdown()) {
            throw new IllegalStateException(
                    "Remote Command Scheduler đã dừng."
            );
        }

        if (!started.compareAndSet(false, true)) {
            System.out.println(
                    "Remote Command Scheduler đã được khởi động."
            );
            return;
        }

        try {
            scheduler.scheduleWithFixedDelay(
                    this::pollCommandsSafely,
                    INITIAL_DELAY_MS,
                    POLLING_INTERVAL_MS,
                    TimeUnit.MILLISECONDS
            );

            System.out.println(
                    "Remote Command Scheduler đã khởi động. "
                            + "Chu kỳ polling: "
                            + POLLING_INTERVAL_MS
                            + " ms."
            );

        } catch (RuntimeException e) {
            started.set(false);

            throw new IllegalStateException(
                    "Không thể khởi động Remote Command Scheduler.",
                    e
            );
        }
    }

    /**
     * Bao ngoài tác vụ polling để một lỗi thông thường
     * không làm dừng các lần polling tiếp theo.
     */
    private void pollCommandsSafely() {

        try {
            pollCommands();

        } catch (Exception e) {
            System.err.println(
                    "[REMOTE] Lỗi polling: "
                            + safeMessage(e)
            );
        }
    }

    /**
     * Lấy danh sách lệnh đang chờ từ Server.
     */
    private void pollCommands() {

        if (!polling.compareAndSet(false, true)) {
            return;
        }

        try {
            List<RemoteCommandData> commands =
                    serverClient.getPendingCommands();

            if (commands == null || commands.isEmpty()) {
                return;
            }

            for (RemoteCommandData command : commands) {

                if (Thread.currentThread().isInterrupted()) {
                    return;
                }

                if (!isValidCommand(command)) {
                    System.err.println(
                            "[REMOTE] Bỏ qua lệnh không hợp lệ."
                    );
                    continue;
                }

                /*
                 * Giao lệnh cho luồng xử lý riêng, vòng polling
                 * quay lại hỏi Server ngay lập tức.
                 */
                dispatch(command);
            }

        } finally {
            polling.set(false);
        }
    }

    /**
     * KILL_PROCESS chạy song song; các lệnh khác chạy tuần tự.
     */
    private void dispatch(RemoteCommandData command) {

        // KILL_PROCESS và LIST_PROCESSES chạy song song: nhanh, độc lập,
        // không được phép bị chặn sau Shutdown/Restart/chia sẻ màn hình.
        String type = command.getCommandType().trim();

        boolean parallel = "KILL_PROCESS".equalsIgnoreCase(type)
                || "LIST_PROCESSES".equalsIgnoreCase(type);

        ExecutorService target = parallel ? killWorker : serialWorker;

        try {
            target.execute(() -> runCommandSafely(command));

        } catch (RejectedExecutionException e) {
            System.err.println(
                    "[REMOTE] Không thể giao commandId="
                            + command.getCommandId()
                            + " (Scheduler đã dừng)."
            );
        }
    }

    private void runCommandSafely(RemoteCommandData command) {

        try {
            processCommand(command);

        } catch (Exception e) {
            System.err.println(
                    "[REMOTE] Lỗi xử lý commandId="
                            + command.getCommandId()
                            + ": "
                            + safeMessage(e)
            );
        }
    }

    /**
     * Báo RUNNING, thử lại vài lần nếu mạng chập chờn.
     */
    private boolean markRunningWithRetry(Long commandId) {

        for (int attempt = 1; attempt <= HTTP_RETRY_ATTEMPTS; attempt++) {

            if (serverClient.markCommandRunning(commandId)) {
                return true;
            }

            if (attempt < HTTP_RETRY_ATTEMPTS) {
                sleepQuietly(HTTP_RETRY_DELAY_MS);
            }
        }

        return false;
    }

    /**
     * Báo kết quả, thử lại vài lần nếu mạng chập chờn.
     * Nếu không gửi được, lệnh đã chạy xong vẫn nằm ở RUNNING
     * rồi bị TIMEOUT - nhìn như "thất bại" dù đã thực hiện thành công.
     */
    private boolean reportWithRetry(
            Long commandId,
            boolean success,
            String result,
            String errorMessage) {

        for (int attempt = 1; attempt <= HTTP_RETRY_ATTEMPTS; attempt++) {

            if (serverClient.reportCommandResult(
                    commandId,
                    success,
                    result,
                    errorMessage)) {

                return true;
            }

            if (attempt < HTTP_RETRY_ATTEMPTS) {
                sleepQuietly(HTTP_RETRY_DELAY_MS);
            }
        }

        return false;
    }

    /**
     * Gửi danh sách tiến trình lên Server (thử lại vài lần).
     *
     * @return nội dung ngắn để ghi vào kết quả lệnh
     */
    private String uploadProcessList(Long commandId, String json) {

        for (int attempt = 1; attempt <= HTTP_RETRY_ATTEMPTS; attempt++) {

            if (serverClient.uploadProcessList(commandId, json)) {
                return "Đã gửi danh sách tiến trình.";
            }

            if (attempt < HTTP_RETRY_ATTEMPTS) {
                sleepQuietly(HTTP_RETRY_DELAY_MS);
            }
        }

        throw new IllegalStateException(
                "Không gửi được danh sách tiến trình lên Server."
        );
    }

    private void sleepQuietly(long millis) {

        try {
            Thread.sleep(millis);

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Kiểm tra dữ liệu lệnh tối thiểu.
     */
    private boolean isValidCommand(RemoteCommandData command) {

        return command != null
                && command.getCommandId() != null
                && command.getCommandId() > 0
                && command.getCommandType() != null
                && !command.getCommandType().isBlank();
    }

    /**
     * Xử lý một lệnh Remote.
     */
    private void processCommand(RemoteCommandData command) {

        Long commandId = command.getCommandId();

        /*
         * Nếu lệnh đã được thực thi hoặc đã được đánh dấu
         * xử lý trong phiên hiện tại thì không chạy lại.
         */
        if (processingCommands.contains(commandId)) {
            return;
        }

        /*
         * Chưa thực thi lệnh cho đến khi Server xác nhận
         * chuyển trạng thái sang RUNNING.
         */
        boolean markedRunning =
                markRunningWithRetry(commandId);

        if (!markedRunning) {
            /*
             * Chưa biết chắc Server có chấp nhận chuyển trạng
             * thái hay không. Không thực thi lệnh.
             *
             * Không giữ ID trong Set ở trường hợp này:
             * lần polling sau có thể kiểm tra lại với Server.
             */
            System.err.println(
                    "[REMOTE] Không xác nhận được trạng thái RUNNING "
                            + "cho commandId=" + commandId
                            + ". Không thực thi lệnh."
            );

            return;
        }

        /*
         * Chỉ ghi nhận sau khi Server xác nhận RUNNING.
         */
        if (!processingCommands.add(commandId)) {
            System.err.println(
                    "[REMOTE] commandId=" + commandId
                            + " đã được xử lý trong phiên hiện tại."
            );
            return;
        }

        System.out.println(
                "[REMOTE] Bắt đầu thực thi commandId="
                        + commandId
                        + ", type="
                        + command.getCommandType()
        );

        try {
            /*
             * Thực thi lệnh trên máy Client đang chạy Agent.
             */
            String result = commandExecutor.execute(command);

            /*
             * LIST_PROCESSES: kết quả là JSON lớn, gửi qua endpoint riêng
             * TRƯỚC khi báo COMPLETED để giao diện thấy COMPLETED là có
             * dữ liệu ngay.
             */
            if ("LIST_PROCESSES".equalsIgnoreCase(
                    command.getCommandType().trim())) {

                result = uploadProcessList(commandId, result);
            }

            /*
             * Gửi kết quả thành công về Server.
             */
            boolean reported =
                    reportWithRetry(
                            commandId,
                            true,
                            result,
                            null
                    );

            if (!reported) {
                /*
                 * Không chạy lại lệnh.
                 * Kết quả có thể đã được Server lưu nhưng
                 * phản hồi xác nhận bị mất.
                 */
                System.err.println(
                        "[REMOTE] Chưa nhận được xác nhận kết quả "
                                + "từ Server cho commandId="
                                + commandId
                                + ". Không thực thi lại."
                );

                return;
            }

            System.out.println(
                    "[REMOTE] Server đã xác nhận kết quả "
                            + "commandId=" + commandId
            );

        } catch (InterruptedException e) {

            Thread.currentThread().interrupt();

            System.err.println(
                    "[REMOTE] Tác vụ commandId="
                            + commandId
                            + " bị gián đoạn."
            );

            reportFailure(
                    commandId,
                    "Tác vụ Agent bị gián đoạn. "
                            + "Cần kiểm tra trạng thái thực tế "
                            + "nếu đây là lệnh Shutdown hoặc Restart."
            );

        } catch (Exception e) {

            String errorMessage = safeMessage(e);

            System.err.println(
                    "[REMOTE] Thực thi commandId="
                            + commandId
                            + " gặp lỗi: "
                            + errorMessage
            );

            /*
             * Báo lỗi về Server.
             *
             * Với lệnh Shutdown/Restart bị timeout, trạng thái
             * thực tế có thể chưa xác định. Server không nên
             * hiểu FAILED là bằng chứng chắc chắn máy chưa
             * thực hiện thao tác.
             */
            reportFailure(
                    commandId,
                    errorMessage
            );
        }

        /*
         * Cố ý không xóa commandId khỏi processingCommands.
         *
         * Nếu việc báo kết quả thất bại, không tự động
         * thực thi lại lệnh nguy hiểm trong phiên này.
         */
    }

    /**
     * Báo kết quả thất bại về Server.
     */
    private void reportFailure(
            Long commandId,
            String errorMessage) {

        try {
            boolean reported =
                    reportWithRetry(
                            commandId,
                            false,
                            null,
                            errorMessage
                    );

            if (reported) {
                System.out.println(
                        "[REMOTE] Server đã xác nhận kết quả lỗi "
                                + "commandId=" + commandId
                );

            } else {
                System.err.println(
                        "[REMOTE] Chưa xác nhận được kết quả lỗi "
                                + "commandId=" + commandId
                                + ". Không tự động chạy lại lệnh."
                );
            }

        } catch (Exception e) {
            System.err.println(
                    "[REMOTE] Không thể báo lỗi commandId="
                            + commandId
                            + ": "
                            + safeMessage(e)
            );
        }
    }

    /**
     * Lấy thông báo lỗi an toàn để ghi log.
     */
    private String safeMessage(Exception e) {

        String message = e.getMessage();

        if (message == null || message.isBlank()) {
            return e.getClass().getSimpleName();
        }

        return message;
    }

    /**
     * Dừng quá trình polling.
     */
    public void stop() {

        if (scheduler.isShutdown()) {
            return;
        }

        scheduler.shutdownNow();
        killWorker.shutdownNow();
        serialWorker.shutdownNow();

        System.out.println(
                "[REMOTE] Remote Command Scheduler đã dừng."
        );
    }

    /**
     * Cho phép đóng Scheduler bằng try-with-resources
     * nếu kiến trúc khởi tạo Agent cần sử dụng cách này.
     */
    @Override
    public void close() {
        stop();
    }
}