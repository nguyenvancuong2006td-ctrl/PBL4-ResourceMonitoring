package com.pbl4.server.service;

import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Giữ tạm trong bộ nhớ danh sách tiến trình đầy đủ do Agent gửi lên cho
 * lệnh LIST_PROCESSES. Không lưu vào DB: dữ liệu chỉ có giá trị vài giây,
 * mỗi lần có thể vài trăm tiến trình kèm dòng lệnh.
 */
@Component
public class ProcessListCache {

    // Giao diện lấy dữ liệu ngay sau khi lệnh COMPLETED nên TTL ngắn là đủ.
    private static final long TTL_MILLIS = 2 * 60 * 1000L;

    // Chặn bộ nhớ phình ra khi nhiều người dùng bấm làm mới liên tục.
    private static final int MAX_ENTRIES = 200;

    private record Entry(String json, long expiresAt) {
    }

    private final Map<Long, Entry> entries = new ConcurrentHashMap<>();

    public void put(Long commandId, String json) {

        long now = System.currentTimeMillis();

        entries.values().removeIf(entry -> entry.expiresAt() < now);

        while (entries.size() >= MAX_ENTRIES) {

            Long oldestKey = entries.entrySet().stream()
                    .min(Comparator.comparingLong(
                            e -> e.getValue().expiresAt()))
                    .map(Map.Entry::getKey)
                    .orElse(null);

            if (oldestKey == null) {
                break;
            }

            entries.remove(oldestKey);
        }

        entries.put(commandId, new Entry(json, now + TTL_MILLIS));
    }

    /**
     * @return JSON danh sách tiến trình, hoặc null nếu chưa có / đã hết hạn
     */
    public String get(Long commandId) {

        Entry entry = entries.get(commandId);

        if (entry == null) {
            return null;
        }

        if (entry.expiresAt() < System.currentTimeMillis()) {
            entries.remove(commandId);
            return null;
        }

        return entry.json();
    }
}