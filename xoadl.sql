USE pbl4_monitor;

-- =======================================================
-- Dọn dữ liệu giám sát cũ
-- CHẠY FILE NÀY TRƯỚC KHI KHỞI ĐỘNG LẠI SERVER
-- (spring.jpa.hibernate.ddl-auto=none nên Hibernate không tự tạo index)
-- =======================================================

-- DataRetentionService tìm ranh giới xóa theo received_at.
-- Index hiện có (client_id, collected_at) không dùng được cho điều kiện
-- này khi không lọc theo client_id.
CREATE INDEX idx_snapshot_received_at
    ON monitoring_snapshots (received_at);

-- Kiểm tra sau khi chạy:
--   SHOW INDEX FROM monitoring_snapshots;
--   SELECT COUNT(*) FROM monitoring_snapshots;
--   SELECT COUNT(*) FROM process_info;