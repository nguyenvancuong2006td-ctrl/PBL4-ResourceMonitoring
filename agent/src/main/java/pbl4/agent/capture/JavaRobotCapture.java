package pbl4.agent.capture;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import pbl4.agent.util.LatestSlot;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.MemoryCacheImageOutputStream;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.MouseInfo;
import java.awt.Point;
import java.awt.PointerInfo;
import java.awt.Polygon;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Robot;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * Thu màn hình bằng Java thuần (java.awt.Robot), không cần Python.
 *
 * Dùng cho máy Client chạy X11. Trên Wayland, Robot chỉ chụp được
 * cửa sổ XWayland (thường ra màn đen) nên Agent dùng script Python + Portal.
 *
 * Giao diện giống ScreenCaptureProcess để ScreenSharingService dùng chung:
 *   - frameListener : nhận từng khung hình JPEG
 *   - eventListener : nhận JSON sự kiện STATUS / ERROR
 *   - exitListener  : được gọi khi việc thu bị lỗi và dừng ngoài ý muốn;
 *                     KHÔNG được gọi khi chính Agent chủ động dừng
 *
 * Điều kiện chạy:
 *   - Agent chạy trong phiên đồ họa của người dùng (có DISPLAY)
 *   - Java đầy đủ (không phải bản "-headless") và đã tắt chế độ headless
 *     (AgentApplication gọi setHeadless(false))
 *
 * Màn hình đứng yên thì không gửi lại khung hình giống hệt, nhưng vẫn gửi
 * một khung mỗi KEEP_ALIVE_SECONDS giây để Viewer luôn bắt kịp.
 */
public class JavaRobotCapture implements AutoCloseable {

    private static final long STOP_TIMEOUT_MS = 3000;

    // Màn hình không đổi thì vẫn gửi lại một khung sau chừng này giây
    private static final long KEEP_ALIVE_SECONDS = 5;
    private static final long KEEP_ALIVE_NANOS =
            TimeUnit.SECONDS.toNanos(KEEP_ALIVE_SECONDS);

    // Khi có thao tác chuột/bàn phím từ xa, thu nhanh hơn trong chừng này
    // thời gian để hiệu ứng (mở menu, gõ chữ...) hiện ra gần như tức thì
    private static final long BOOST_NANOS = TimeUnit.MILLISECONDS.toNanos(600);
    private static final int BOOST_FPS = 30;

    private static final long STATS_INTERVAL_NANOS = 10_000_000_000L;

    /** Ảnh chụp + vị trí con trỏ, chuyền từ luồng thu sang luồng mã hóa. */
    private static final class Job {

        final BufferedImage shot;
        final Point cursor;

        Job(BufferedImage shot, Point cursor) {
            this.shot = shot;
            this.cursor = cursor;
        }
    }

    private final int fps;
    private final int maxWidth;
    private final float quality;

    // Hộp thư giữa luồng thu và luồng mã hóa: chỉ giữ ảnh mới nhất, nên
    // mã hóa chậm thì ảnh cũ bị bỏ chứ không xếp hàng
    private final LatestSlot<Job> jobSlot = new LatestSlot<>();

    private volatile boolean forceNext = false;
    private volatile long boostUntil = 0;
    private volatile boolean streamingAnnounced = false;

    private final Consumer<byte[]> frameListener;
    private final Consumer<String> eventListener;
    private final IntConsumer exitListener;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private final AtomicBoolean stopping = new AtomicBoolean(false);

    private volatile Thread thread;
    private volatile Thread encodeThread;

    // Chỉ dùng trên luồng thu (được khởi tạo trước khi luồng chạy)
    private Robot robot;
    private Rectangle screenBounds;
    private ImageWriter writer;
    private ImageWriteParam writeParam;

    /**
     * @param fps           số khung hình tối đa mỗi giây (1-60)
     * @param maxWidth      chiều rộng tối đa, 0 = không thu nhỏ
     * @param quality       chất lượng JPEG 1-100
     * @param frameListener nhận từng khung hình JPEG
     * @param eventListener nhận JSON sự kiện STATUS / ERROR
     * @param exitListener  được gọi khi việc thu lỗi và dừng ngoài ý muốn
     */
    public JavaRobotCapture(
            int fps,
            int maxWidth,
            int quality,
            Consumer<byte[]> frameListener,
            Consumer<String> eventListener,
            IntConsumer exitListener) {

        if (fps < 1 || fps > 60) {
            throw new IllegalArgumentException(
                    "FPS phải nằm trong khoảng 1-60.");
        }

        if (maxWidth < 0) {
            throw new IllegalArgumentException(
                    "Chiều rộng tối đa không được âm.");
        }

        if (quality < 1 || quality > 100) {
            throw new IllegalArgumentException(
                    "Chất lượng JPEG phải nằm trong khoảng 1-100.");
        }

        if (frameListener == null
                || eventListener == null
                || exitListener == null) {

            throw new IllegalArgumentException(
                    "Listener không được null.");
        }

        this.fps = fps;
        this.maxWidth = maxWidth;
        this.quality = quality / 100f;
        this.frameListener = frameListener;
        this.eventListener = eventListener;
        this.exitListener = exitListener;
    }

    /**
     * Khởi tạo Robot, bộ mã hóa JPEG và bắt đầu thu.
     *
     * @throws IOException nếu không thu được màn hình trên máy này
     */
    public synchronized void start() throws IOException {

        if (thread != null) {
            throw new IllegalStateException(
                    "Việc thu màn hình đã được khởi chạy.");
        }

        if (GraphicsEnvironment.isHeadless()) {
            throw new IOException(
                    "Java đang chạy ở chế độ headless nên không thu được "
                            + "màn hình. Hãy chạy Agent trong phiên đồ họa "
                            + "(có DISPLAY) và dùng Java đầy đủ, không phải "
                            + "bản \"-headless\".");
        }

        try {
            robot = new Robot();

            screenBounds = GraphicsEnvironment
                    .getLocalGraphicsEnvironment()
                    .getDefaultScreenDevice()
                    .getDefaultConfiguration()
                    .getBounds();

        } catch (Throwable e) {

            // AWTException, HeadlessException, AWTError (không kết nối được
            // X server), UnsatisfiedLinkError (thiếu thư viện AWT)...
            throw new IOException(
                    "Không khởi tạo được Java Robot: " + describe(e)
                            + ". Kiểm tra Agent đang chạy trong phiên đồ "
                            + "họa X11 và Java không phải bản \"-headless\".",
                    e);
        }

        initEncoder();

        System.out.println(
                "[JAVA CAPTURE] Bắt đầu thu: " + screenBounds.width + "x"
                        + screenBounds.height + ", fps=" + fps
                        + ", max-width=" + maxWidth
                        + ", quality=" + Math.round(quality * 100));

        Thread enc = new Thread(this::encodeLoop, "java-robot-encode");
        enc.setDaemon(true);

        encodeThread = enc;

        Thread t = new Thread(this::captureLoop, "java-robot-capture");
        t.setDaemon(true);

        thread = t;

        enc.start();
        t.start();
    }

    /**
     * Báo có thao tác điều khiển từ xa. Gọi cho mỗi sự kiện INPUT (rất rẻ):
     * thu màn hình ngay và giữ nhịp cao thêm một lúc.
     */
    public void noteActivity() {

        long now = System.nanoTime();

        boolean wasIdle = now - boostUntil > 0;

        boostUntil = now + BOOST_NANOS;

        if (wasIdle) {

            forceNext = true;

            Thread t = thread;

            if (t != null) {
                LockSupport.unpark(t);
            }
        }
    }

    private void initEncoder() throws IOException {

        Iterator<ImageWriter> writers =
                ImageIO.getImageWritersByFormatName("jpeg");

        if (!writers.hasNext()) {
            throw new IOException(
                    "Java không có bộ mã hóa JPEG.");
        }

        writer = writers.next();

        writeParam = writer.getDefaultWriteParam();
        writeParam.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
        writeParam.setCompressionQuality(quality);
        writeParam.setProgressiveMode(ImageWriteParam.MODE_DISABLED);
    }

    // ==================================================================
    // VÒNG LẶP THU
    // ==================================================================

    /**
     * Luồng 1: chụp màn hình theo nhịp, phát hiện thay đổi, chuyển ảnh mới
     * nhất sang luồng mã hóa. Không mã hóa, không chờ mạng nên nhịp chụp
     * luôn đều.
     */
    private void captureLoop() {

        final long idleInterval = 1_000_000_000L / fps;
        final long boostInterval = 1_000_000_000L / Math.max(fps, BOOST_FPS);

        long nextTick = System.nanoTime();
        long lastQueuedAt = 0;

        boolean queuedAny = false;

        int[] previousPixels = null;
        Point previousCursor = null;

        try {
            while (!stopping.get()) {

                forceNext = false;

                BufferedImage shot = robot.createScreenCapture(screenBounds);
                Point cursor = readCursor();
                int[] pixels = pixelsOf(shot);

                boolean unchanged = queuedAny
                        && pixels != null
                        && previousPixels != null
                        && Arrays.equals(pixels, previousPixels)
                        && Objects.equals(cursor, previousCursor);

                boolean keepAliveDue =
                        System.nanoTime() - lastQueuedAt >= KEEP_ALIVE_NANOS;

                if (!unchanged || keepAliveDue) {

                    jobSlot.put(new Job(shot, cursor));

                    lastQueuedAt = System.nanoTime();
                    queuedAny = true;
                }

                previousPixels = pixels;
                previousCursor = cursor;

                boolean boosted = System.nanoTime() - boostUntil < 0;

                nextTick += boosted ? boostInterval : idleInterval;

                // Giữ nhịp; nếu bị chậm thì không cố đuổi kịp
                if (nextTick - System.nanoTime() <= 0) {

                    nextTick = System.nanoTime();

                } else {

                    long wait;

                    // Có thể được đánh thức sớm bởi noteActivity()
                    while (!stopping.get()
                            && !forceNext
                            && (wait = nextTick - System.nanoTime()) > 0) {

                        LockSupport.parkNanos(this, wait);
                    }
                }

                if (forceNext) {
                    nextTick = System.nanoTime();
                }
            }

        } catch (Throwable e) {

            fail(e);

        } finally {

            jobSlot.close();
        }
    }

    /**
     * Luồng 2: nhận ảnh mới nhất, vẽ con trỏ / thu nhỏ, mã hóa JPEG rồi giao
     * cho frameListener. Mã hóa chậm hơn nhịp chụp thì ảnh cũ bị bỏ.
     */
    private void encodeLoop() {

        long statsStart = System.nanoTime();
        long frames = 0;
        long bytes = 0;
        long encodeNanos = 0;

        try {
            while (!stopping.get()) {

                Job job = jobSlot.take();

                if (job == null) {
                    return;
                }

                long begin = System.nanoTime();

                byte[] jpeg = encode(render(job.shot, job.cursor));

                long end = System.nanoTime();

                frames++;
                bytes += jpeg.length;
                encodeNanos += end - begin;

                try {
                    frameListener.accept(jpeg);

                } catch (RuntimeException e) {

                    System.err.println(
                            "[JAVA CAPTURE] Lỗi xử lý khung hình: "
                                    + describe(e));
                }

                if (!streamingAnnounced) {

                    streamingAnnounced = true;

                    emit("STATUS", "STREAMING", "Đang truyền màn hình.");
                }

                if (end - statsStart >= STATS_INTERVAL_NANOS) {

                    double seconds = (end - statsStart) / 1e9;

                    System.out.printf(
                            "[JAVA CAPTURE] %.1f fps mã hóa, %.0f KB/khung, "
                                    + "mã hóa mất %.1f ms/khung, bỏ %d ảnh "
                                    + "(mã hóa chậm hơn khâu chụp)%n",
                            frames / seconds,
                            frames == 0 ? 0 : bytes / 1024.0 / frames,
                            frames == 0 ? 0 : encodeNanos / 1e6 / frames,
                            jobSlot.drainReplacedCount());

                    statsStart = end;
                    frames = 0;
                    bytes = 0;
                    encodeNanos = 0;
                }
            }

        } catch (InterruptedException e) {

            Thread.currentThread().interrupt();

        } catch (Throwable e) {

            fail(e);

        } finally {

            writer.dispose();
        }
    }

    /**
     * Một trong hai luồng bị lỗi: báo lỗi, dừng luồng còn lại và báo cho
     * exitListener. Không làm gì nếu Agent đã chủ động dừng.
     */
    private void fail(Throwable e) {

        if (stopping.getAndSet(true)) {
            return;
        }

        System.err.println("[JAVA CAPTURE] Lỗi thu màn hình: " + describe(e));

        emit("ERROR", null, "Lỗi thu màn hình bằng Java: " + describe(e));

        jobSlot.close();

        Thread capture = thread;

        if (capture != null && capture != Thread.currentThread()) {
            capture.interrupt();
        }

        try {
            exitListener.accept(1);

        } catch (RuntimeException ex) {

            System.err.println(
                    "[JAVA CAPTURE] Lỗi xử lý kết thúc: " + describe(ex));
        }
    }

    /**
     * Vẽ khung hình đầu ra: thu nhỏ nếu cần và vẽ con trỏ chuột
     * (Robot không chụp con trỏ).
     *
     * Vẽ sang ảnh mới để không làm thay đổi ảnh gốc, vì mảng điểm ảnh
     * của ảnh gốc được dùng để so sánh với khung hình kế tiếp.
     */
    private BufferedImage render(BufferedImage shot, Point cursor) {

        int sourceWidth = shot.getWidth();
        int sourceHeight = shot.getHeight();

        double scale = (maxWidth > 0 && sourceWidth > maxWidth)
                ? (double) maxWidth / sourceWidth
                : 1.0;

        int width = Math.max(1, (int) Math.round(sourceWidth * scale));
        int height = Math.max(1, (int) Math.round(sourceHeight * scale));

        BufferedImage out =
                new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);

        Graphics2D g = out.createGraphics();

        try {
            if (scale < 1.0) {
                g.setRenderingHint(
                        RenderingHints.KEY_INTERPOLATION,
                        RenderingHints.VALUE_INTERPOLATION_BILINEAR);

                // Ưu tiên tốc độ: độ trễ quan trọng hơn độ mịn khi thu nhỏ
                g.setRenderingHint(
                        RenderingHints.KEY_RENDERING,
                        RenderingHints.VALUE_RENDER_SPEED);
            }

            g.drawImage(shot, 0, 0, width, height, null);

            if (cursor != null) {

                int x = (int) Math.round((cursor.x - screenBounds.x) * scale);
                int y = (int) Math.round((cursor.y - screenBounds.y) * scale);

                if (x >= 0 && y >= 0 && x < width && y < height) {
                    drawCursor(g, x, y);
                }
            }

        } finally {
            g.dispose();
        }

        return out;
    }

    private void drawCursor(Graphics2D g, int x, int y) {

        g.setRenderingHint(
                RenderingHints.KEY_ANTIALIASING,
                RenderingHints.VALUE_ANTIALIAS_ON);

        Polygon arrow = new Polygon(
                new int[] {0, 0, 4, 8, 11, 7, 12},
                new int[] {0, 17, 13, 20, 19, 12, 12},
                7);

        arrow.translate(x, y);

        g.setColor(Color.WHITE);
        g.fillPolygon(arrow);

        g.setColor(Color.BLACK);
        g.drawPolygon(arrow);
    }

    private byte[] encode(BufferedImage image) throws IOException {

        ByteArrayOutputStream bytes = new ByteArrayOutputStream(64 * 1024);

        // Dùng bộ nhớ thay vì file tạm của ImageIO
        try (MemoryCacheImageOutputStream out =
                     new MemoryCacheImageOutputStream(bytes)) {

            writer.setOutput(out);
            writer.write(null, new IIOImage(image, null, null), writeParam);
        }

        return bytes.toByteArray();
    }

    private Point readCursor() {

        try {
            PointerInfo info = MouseInfo.getPointerInfo();

            return info == null ? null : info.getLocation();

        } catch (RuntimeException e) {
            return null;
        }
    }

    private int[] pixelsOf(BufferedImage image) {

        if (image.getRaster().getDataBuffer() instanceof DataBufferInt) {

            return ((DataBufferInt) image.getRaster().getDataBuffer())
                    .getData();
        }

        return null;
    }

    private void emit(String type, String state, String message) {

        try {
            ObjectNode node = objectMapper.createObjectNode();

            node.put("type", type);

            if (state != null) {
                node.put("state", state);
            }

            node.put("message", message);

            eventListener.accept(node.toString());

        } catch (RuntimeException e) {

            System.err.println(
                    "[JAVA CAPTURE] Lỗi gửi sự kiện: " + describe(e));
        }
    }

    private String describe(Throwable e) {

        String message = e.getMessage();

        return message == null || message.isBlank()
                ? e.getClass().getSimpleName()
                : message;
    }

    public boolean isRunning() {

        Thread current = thread;

        return current != null && current.isAlive();
    }

    /**
     * Dừng việc thu màn hình. Có thể gọi nhiều lần.
     */
    @Override
    public void close() {

        if (!stopping.compareAndSet(false, true)) {
            return;
        }

        jobSlot.close();

        Thread capture = thread;
        Thread encode = encodeThread;

        if (capture != null) {
            capture.interrupt();
        }

        if (encode != null) {
            encode.interrupt();
        }

        try {
            if (capture != null) {
                capture.join(STOP_TIMEOUT_MS);
            }

            if (encode != null) {
                encode.join(STOP_TIMEOUT_MS);
            }

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        System.out.println("[JAVA CAPTURE] Đã dừng thu màn hình.");
    }
}