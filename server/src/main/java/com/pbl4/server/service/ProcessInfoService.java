package com.pbl4.server.service;

import com.pbl4.server.dto.request.ProcessDataRequest;
import com.pbl4.server.enums.ProcessStatus;
import com.pbl4.server.model.MonitoringSnapshot;
import com.pbl4.server.model.ProcessInfo;
import com.pbl4.server.repository.ProcessInfoRepository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class ProcessInfoService {

    // Khớp với process_info.name VARCHAR(100).
    private static final int MAX_NAME_LENGTH = 100;

    private static final String INSERT_SQL =
            "INSERT INTO process_info "
                    + "(pid, snapshot_id, name, cpu_usage, memory_usage, status) "
                    + "VALUES (?, ?, ?, ?, ?, ?)";

    private final ProcessInfoRepository processInfoRepository;
    private final JdbcTemplate jdbcTemplate;

    public ProcessInfoService(
            ProcessInfoRepository processInfoRepository,
            JdbcTemplate jdbcTemplate) {

        this.processInfoRepository = processInfoRepository;
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Lưu cả danh sách tiến trình của một snapshot bằng một lệnh batch.
     *
     * Vì sao không dùng processInfoRepository.save() cho từng dòng:
     *   - ProcessInfo có khóa tổng hợp gán tay (pid, snapshot_id) và không
     *     có @Version nên save() đi qua merge(): Hibernate SELECT trước rồi
     *     mới INSERT (gấp đôi số câu lệnh).
     *   - Hibernate không gom batch được với IDENTITY.
     *
     * Với rewriteBatchedStatements=true trong JDBC URL, driver gộp batch
     * thành vài câu INSERT nhiều dòng.
     *
     * JdbcTemplate dùng chung connection với transaction đang mở của
     * MonitoringDataService (cùng DataSource), nên nếu lỗi thì rollback
     * cùng snapshot.
     */
    public void saveAll(
            Long snapshotId,
            List<ProcessDataRequest> processes) {

        if (processes == null || processes.isEmpty()) {
            return;
        }

        // Một PID chỉ được xuất hiện một lần trong một snapshot
        // (khóa chính là (pid, snapshot_id)).
        Map<Long, ProcessDataRequest> unique = new LinkedHashMap<>();

        for (ProcessDataRequest process : processes) {
            unique.putIfAbsent((long) process.getProcessId(), process);
        }

        List<Object[]> batch = new ArrayList<>(unique.size());

        for (Map.Entry<Long, ProcessDataRequest> entry : unique.entrySet()) {

            ProcessDataRequest process = entry.getValue();

            String name = process.getProcessName().trim();

            if (name.length() > MAX_NAME_LENGTH) {
                name = name.substring(0, MAX_NAME_LENGTH);
            }

            batch.add(new Object[] {
                    entry.getKey(),
                    snapshotId,
                    name,
                    process.getCpuUsage(),
                    (double) process.getMemoryUsage(),
                    // Tiến trình còn tồn tại tại thời điểm Agent gửi dữ liệu.
                    ProcessStatus.RUNNING.name()
            });
        }

        jdbcTemplate.batchUpdate(INSERT_SQL, batch);
    }

    /**
     * Giữ lại để tương thích code cũ. Luồng giám sát định kỳ
     * dùng saveAll().
     */
    public ProcessInfo saveProcess(
            MonitoringSnapshot snapshot,
            Long pid,
            String name,
            Double cpuUsage,
            Double memoryUsage) {

        ProcessInfo processInfo = new ProcessInfo();

        processInfo.setPid(pid);
        processInfo.setSnapshot(snapshot);
        processInfo.setSnapshotId(snapshot.getSnapshotId());
        processInfo.setName(name);
        processInfo.setCpuUsage(cpuUsage);
        processInfo.setMemoryUsage(memoryUsage);
        processInfo.setStatus(ProcessStatus.RUNNING);

        return processInfoRepository.save(processInfo);
    }

    public List<ProcessInfo> getProcessesBySnapshot(Long snapshotId) {

        return processInfoRepository.findBySnapshotSnapshotId(snapshotId);
    }
}