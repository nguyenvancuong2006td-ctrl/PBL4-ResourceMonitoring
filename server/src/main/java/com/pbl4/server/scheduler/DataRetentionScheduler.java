package com.pbl4.server.scheduler;

import com.pbl4.server.service.DataRetentionService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Chạy dọn dữ liệu giám sát cũ định kỳ.
 *
 * Mặc định chạy mỗi giờ (phút 15). Chạy thường xuyên với lượng nhỏ nhẹ
 * hơn nhiều so với dồn một lần xóa lớn mỗi đêm.
 *
 * Lưu ý: cần spring.task.scheduling.pool.size >= 2 trong
 * application.properties, nếu không lần dọn dài sẽ chặn
 * OfflineDetectionScheduler và CommandTimeoutScheduler.
 */
@Component
public class DataRetentionScheduler {

    private static final Logger logger =
            LoggerFactory.getLogger(DataRetentionScheduler.class);

    private final DataRetentionService dataRetentionService;
    private final boolean enabled;

    public DataRetentionScheduler(
            DataRetentionService dataRetentionService,
            @Value("${app.retention.enabled:true}") boolean enabled) {

        this.dataRetentionService = dataRetentionService;
        this.enabled = enabled;
    }

    @Scheduled(cron = "${app.retention.cron:0 15 * * * *}")
    public void purgeOldMonitoringData() {

        if (!enabled) {
            return;
        }

        try {
            dataRetentionService.purgeExpiredData();
        } catch (Exception e) {
            logger.error(
                    "Lỗi khi dọn dữ liệu giám sát cũ: {}",
                    e.getMessage(),
                    e
            );
        }
    }
}