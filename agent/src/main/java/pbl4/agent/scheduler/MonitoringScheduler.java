package pbl4.agent.scheduler;

import pbl4.agent.client.ServerClient;
import pbl4.agent.config.AgentConfig;
import pbl4.agent.model.MonitoringData;
import pbl4.agent.monitoring.MonitoringService;

import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Thu thập và gửi dữ liệu giám sát lên Server.
 *
 * Chu kỳ lấy từ ServerClient (cấu hình "Chu kỳ thu thập dữ liệu" trên
 * Server, Agent nhận qua heartbeat). Mỗi lần chạy xong tự đặt lịch cho lần
 * kế tiếp, nên đổi cấu hình có hiệu lực từ lần kế tiếp mà không cần
 * khởi động lại Agent.
 */
public class MonitoringScheduler {

    private final MonitoringService monitoringService;
    private final ServerClient serverClient;
    private final AgentConfig config;

    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor();

    private volatile boolean running = false;

    public MonitoringScheduler(
            MonitoringService monitoringService,
            ServerClient serverClient,
            AgentConfig config) {

        this.monitoringService = monitoringService;
        this.serverClient = serverClient;
        this.config = config;
    }

    public void start() {

        running = true;

        scheduleNext(0);

        System.out.println(
                "Monitoring Scheduler started - interval: "
                        + serverClient.getCollectionIntervalSeconds()
                        + " seconds (đổi theo cấu hình của Server)"
        );
    }

    private void scheduleNext(long delayMillis) {

        if (!running) {
            return;
        }

        try {
            scheduler.schedule(
                    this::collectAndSend,
                    delayMillis,
                    TimeUnit.MILLISECONDS
            );
        } catch (RejectedExecutionException e) {
            // Scheduler đã dừng, không đặt lịch nữa.
        }
    }

    private void collectAndSend() {

        // Tác vụ đã đặt lịch trước khi stop() thì bỏ qua.
        if (!running) {
            return;
        }

        long startedAt = System.nanoTime();

        try {

            System.out.println();
            System.out.println(
                    "========== COLLECT MONITORING =========="
            );

            MonitoringData data =
                    monitoringService.collect(
                            config.getAgentId()
                    );

            System.out.println(data);

            boolean success =
                    serverClient.sendMonitoringData(data);

            if (success) {

                System.out.println(
                        "Monitoring data sent successfully"
                );

            } else {

                System.out.println(
                        "Monitoring data send failed"
                );
            }

        } catch (Exception e) {

            System.out.println(
                    "Monitoring error: "
                            + e.getMessage()
            );

        } finally {

            // Trừ thời gian thu thập và gửi để chu kỳ giữ đúng như cấu hình.
            long elapsedMillis =
                    (System.nanoTime() - startedAt) / 1_000_000L;

            long intervalMillis =
                    serverClient.getCollectionIntervalSeconds() * 1000L;

            scheduleNext(
                    Math.max(0L, intervalMillis - elapsedMillis)
            );
        }
    }

    public void stop() {

        running = false;

        scheduler.shutdown();

        System.out.println(
                "Monitoring Scheduler stopped"
        );
    }
}