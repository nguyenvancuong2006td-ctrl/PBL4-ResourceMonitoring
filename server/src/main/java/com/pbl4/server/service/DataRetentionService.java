package com.pbl4.server.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicBoolean;


@Service
public class DataRetentionService {

    private static final Logger logger =
            LoggerFactory.getLogger(DataRetentionService.class);

    private final JdbcTemplate jdbcTemplate;

    private final int processRetentionHours;
    private final int metricRetentionDays;
    private final int batchSize;
    private final long pauseMillis;

    // Chống chạy chồng khi lần dọn trước chưa xong.
    private final AtomicBoolean running = new AtomicBoolean(false);

    public DataRetentionService(
            JdbcTemplate jdbcTemplate,
            @Value("${app.retention.process-hours:6}")
            int processRetentionHours,
            @Value("${app.retention.metric-days:7}")
            int metricRetentionDays,
            @Value("${app.retention.batch-size:5000}")
            int batchSize,
            @Value("${app.retention.pause-millis:50}")
            long pauseMillis) {

        this.jdbcTemplate = jdbcTemplate;
        this.processRetentionHours = Math.max(1, processRetentionHours);
        this.metricRetentionDays = Math.max(1, metricRetentionDays);
        this.batchSize = Math.max(100, batchSize);
        this.pauseMillis = Math.max(0, pauseMillis);
    }

    /**
     * Xóa toàn bộ dữ liệu giám sát đã quá hạn.
     */
    public void purgeExpiredData() {

        if (!running.compareAndSet(false, true)) {
            logger.warn(
                    "Lần dọn dữ liệu trước chưa kết thúc, bỏ qua lần này."
            );
            return;
        }

        long startedAt = System.currentTimeMillis();

        try {
            LocalDateTime now = LocalDateTime.now();

            // 1. process_info: hạn ngắn.
            Long processBoundary = findBoundarySnapshotId(
                    now.minusHours(processRetentionHours)
            );

            int processDeleted = 0;

            if (processBoundary != null) {
                processDeleted = deleteInChunks(
                        "process_info", processBoundary
                );
            }

            // 2. Metric + snapshot: hạn dài.
            Long metricBoundary = findBoundarySnapshotId(
                    now.minusDays(metricRetentionDays)
            );

            int metricDeleted = 0;
            int snapshotDeleted = 0;

            if (metricBoundary != null) {

                // Bảng con trước, bảng cha sau.
                metricDeleted += deleteInChunks(
                        "process_info", metricBoundary);
                metricDeleted += deleteInChunks(
                        "cpu_metrics", metricBoundary);
                metricDeleted += deleteInChunks(
                        "memory_metrics", metricBoundary);
                metricDeleted += deleteInChunks(
                        "disk_metrics", metricBoundary);
                metricDeleted += deleteInChunks(
                        "network_metrics", metricBoundary);

                snapshotDeleted = deleteInChunks(
                        "monitoring_snapshots", metricBoundary);
            }

            if (processDeleted > 0
                    || metricDeleted > 0
                    || snapshotDeleted > 0) {

                logger.info(
                        "Dọn dữ liệu giám sát xong trong {} ms: "
                                + "process_info(hạn {}h)={}, "
                                + "metric(hạn {} ngày)={}, snapshot={}",
                        System.currentTimeMillis() - startedAt,
                        processRetentionHours,
                        processDeleted,
                        metricRetentionDays,
                        metricDeleted,
                        snapshotDeleted
                );
            }

        } finally {
            running.set(false);
        }
    }

    /**
     * snapshot_id lớn nhất đã nhận trước thời điểm cutoff.
     * Trả về null nếu không có snapshot nào quá hạn.
     *
     * Dùng received_at (giờ server) thay vì collected_at (giờ Agent)
     * để đồng hồ Agent lệch không làm dữ liệu bị xóa sớm hoặc không bao giờ
     * bị xóa. Cần index idx_snapshot_received_at (xem retention.sql).
     */
    private Long findBoundarySnapshotId(LocalDateTime cutoff) {

        return jdbcTemplate.queryForObject(
                "SELECT MAX(snapshot_id) FROM monitoring_snapshots "
                        + "WHERE received_at < ?",
                Long.class,
                cutoff
        );
    }

    /**
     * Xóa theo lô cho tới khi hết dòng có snapshot_id <= boundary.
     * Tên bảng là hằng số trong code, không lấy từ người dùng.
     */
    private int deleteInChunks(String table, long boundary) {

        String sql = "DELETE FROM " + table
                + " WHERE snapshot_id <= ? LIMIT " + batchSize;

        int total = 0;
        int deleted;

        do {
            deleted = jdbcTemplate.update(sql, boundary);
            total += deleted;

            // Nghỉ ngắn giữa các lô để nhường CPU/IO cho luồng ghi của Agent.
            if (deleted == batchSize && pauseMillis > 0) {
                try {
                    Thread.sleep(pauseMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    logger.warn("Bị ngắt khi đang dọn bảng {}", table);
                    return total;
                }
            }

        } while (deleted == batchSize);

        return total;
    }
}