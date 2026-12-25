package pbl4.agent.scheduler;

import pbl4.agent.client.ServerClient;

import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Gửi heartbeat lên Server.
 *
 * Chu kỳ lấy từ ServerClient (do Server cấu hình và gửi kèm trong phản hồi
 * heartbeat), nên mỗi lần chạy xong sẽ tự đặt lịch cho lần kế tiếp với chu
 * kỳ mới nhất thay vì dùng một chu kỳ cố định.
 */
public class HeartbeatScheduler {

    private final ServerClient serverClient;

    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor();

    private volatile boolean running = false;

    public HeartbeatScheduler(
            ServerClient serverClient) {

        this.serverClient = serverClient;
    }

    public void start() {

        running = true;

        scheduleNext(0);

        System.out.println(
                "Heartbeat Scheduler started - interval: "
                        + serverClient.getHeartbeatIntervalSeconds()
                        + " seconds (đổi theo cấu hình của Server)"
        );
    }

    private void scheduleNext(long delayMillis) {

        if (!running) {
            return;
        }

        try {
            scheduler.schedule(
                    this::sendHeartbeat,
                    delayMillis,
                    TimeUnit.MILLISECONDS
            );
        } catch (RejectedExecutionException e) {
            // Scheduler đã dừng, không đặt lịch nữa.
        }
    }

    private void sendHeartbeat() {

        // Tác vụ đã đặt lịch trước khi stop() thì bỏ qua.
        if (!running) {
            return;
        }

        long startedAt = System.nanoTime();

        try {

            boolean success =
                    serverClient.sendHeartbeat();

            if (success) {

                System.out.println(
                        "Heartbeat sent successfully"
                );

            } else {

                System.out.println(
                        "Heartbeat send failed"
                );
            }

        } catch (Exception e) {

            System.out.println(
                    "Heartbeat error: "
                            + e.getMessage()
            );

        } finally {

            // Đọc chu kỳ SAU khi gửi, vì phản hồi vừa rồi có thể
            // mang theo giá trị mới.
            long elapsedMillis =
                    (System.nanoTime() - startedAt) / 1_000_000L;

            long intervalMillis =
                    serverClient.getHeartbeatIntervalSeconds() * 1000L;

            scheduleNext(
                    Math.max(0L, intervalMillis - elapsedMillis)
            );
        }
    }

    public void stop() {

        running = false;

        scheduler.shutdown();

        System.out.println(
                "Heartbeat Scheduler stopped"
        );
    }
}