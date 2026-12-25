package pbl4.agent.util;

/**
 * Hộp thư MỘT ô, "ghi đè": người gửi luôn đặt giá trị mới nhất và không
 * bao giờ bị chặn; người nhận chỉ nhận được giá trị mới nhất, các giá trị
 * cũ chưa kịp lấy sẽ bị bỏ.
 *
 * Đây là nền tảng để truyền hình ảnh độ trễ thấp: khi một khâu phía sau
 * (mã hóa, mạng) chậm hơn khâu phía trước, khung hình cũ bị bỏ thay vì
 * xếp hàng chờ (xếp hàng chính là nguyên nhân làm độ trễ tăng dần).
 */
public final class LatestSlot<T> {

    private final Object lock = new Object();

    private T value;
    private boolean closed;
    private long replaced;

    /** Đặt giá trị mới nhất; trả về ngay. */
    public void put(T item) {

        synchronized (lock) {

            if (closed) {
                return;
            }

            if (value != null) {
                replaced++;
            }

            value = item;
            lock.notify();
        }
    }

    /**
     * Chờ và lấy giá trị mới nhất.
     *
     * @return null nếu hộp thư đã đóng
     */
    public T take() throws InterruptedException {

        synchronized (lock) {

            while (value == null && !closed) {
                lock.wait();
            }

            T result = value;
            value = null;

            return result;
        }
    }

    /** Số giá trị đã bị ghi đè (tức số khung hình bị bỏ) kể từ lần gọi trước. */
    public long drainReplacedCount() {

        synchronized (lock) {

            long result = replaced;
            replaced = 0;

            return result;
        }
    }

    public void close() {

        synchronized (lock) {
            closed = true;
            value = null;
            lock.notifyAll();
        }
    }
}