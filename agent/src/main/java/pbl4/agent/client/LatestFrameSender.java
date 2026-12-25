package pbl4.agent.client;

import pbl4.agent.util.LatestSlot;

/**
 * Gửi khung hình lên Server trên một luồng riêng, chỉ giữ khung MỚI NHẤT.
 *
 * Trước đây khung hình được gửi ngay trên luồng thu / luồng đọc stdout và
 * chờ gửi xong (có thể tới 10 giây). Mạng chậm một nhịp là cả luồng thu bị
 * kẹt và khung hình cũ bị gửi đi sau đó. Giờ luồng thu chỉ việc "bỏ khung
 * vào hộp thư" rồi chạy tiếp; luồng gửi lấy khung mới nhất mỗi khi rảnh,
 * nên khung hình đến Server luôn là hình mới nhất có thể.
 */
public final class LatestFrameSender implements AutoCloseable {

    /** Cách gửi thật sự một khung hình (ném lỗi nếu kết nối hỏng). */
    public interface Sink {
        void send(byte[] frame) throws Exception;
    }

    /** Được gọi (một lần) khi gửi thất bại. */
    public interface FailureListener {
        void onFailure(Exception error);
    }

    private static final long STATS_INTERVAL_NANOS = 10_000_000_000L;

    private final Sink sink;
    private final FailureListener failureListener;

    private final LatestSlot<byte[]> slot = new LatestSlot<>();
    private final Thread thread;

    private volatile boolean closed = false;

    public LatestFrameSender(Sink sink, FailureListener failureListener) {

        this.sink = sink;
        this.failureListener = failureListener;

        this.thread = new Thread(this::run, "screen-frame-sender");
        this.thread.setDaemon(true);
        this.thread.start();
    }

    /** Đưa khung hình vào hộp thư; không bao giờ chặn. */
    public void submit(byte[] frame) {
        slot.put(frame);
    }

    private void run() {

        long statsStart = System.nanoTime();
        long sentFrames = 0;
        long sentBytes = 0;
        long sendNanos = 0;

        try {
            while (!closed) {

                byte[] frame = slot.take();

                if (frame == null) {
                    return;
                }

                long begin = System.nanoTime();

                sink.send(frame);

                long end = System.nanoTime();

                sentFrames++;
                sentBytes += frame.length;
                sendNanos += end - begin;

                if (end - statsStart >= STATS_INTERVAL_NANOS) {

                    double seconds = (end - statsStart) / 1e9;

                    System.out.printf(
                            "[FRAME SENDER] %.1f fps gửi, %.0f KB/khung, "
                                    + "gửi mất %.1f ms/khung, bỏ %d khung "
                                    + "(mạng chậm hơn khâu thu)%n",
                            sentFrames / seconds,
                            sentFrames == 0 ? 0 : sentBytes / 1024.0 / sentFrames,
                            sentFrames == 0 ? 0 : sendNanos / 1e6 / sentFrames,
                            slot.drainReplacedCount());

                    statsStart = end;
                    sentFrames = 0;
                    sentBytes = 0;
                    sendNanos = 0;
                }
            }

        } catch (InterruptedException e) {

            Thread.currentThread().interrupt();

        } catch (Exception e) {

            if (!closed) {
                failureListener.onFailure(e);
            }
        }
    }

    @Override
    public void close() {

        closed = true;

        slot.close();
        thread.interrupt();
    }
}