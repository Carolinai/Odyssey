package org.odyssey.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工单图片缓存测试： OnesClient 用匿名子类假实现（不触网），
 * 覆盖「未命中下载并落盘 / 命中缓存不再下载 / 下载失败不落缓存」三条路径。
 */
class TicketImageStoreTest {

    @TempDir
    Path tempDir;

    private CountingOnes ones;
    private TicketImageStore store;

    private static final byte[] PNG = {1, 2, 3, 4, 5};
    private static final String COOKIE = "ones-uid=x";
    private static final String TICKET = "ticketUuid1";
    private static final String ATT = "attUuid1";

    /** 假 OnesClient：记录 downloadFile 调用次数，固定返回 PNG 字节；failDownload 时抛 IO 异常 */
    static class CountingOnes extends OnesClient {
        final AtomicInteger downloads = new AtomicInteger();
        boolean failDownload = false;

        @Override
        public OnesClient.OnesAttachment fetchAttachment(String cookie, String attachmentUuid) {
            OnesClient.OnesAttachment a = new OnesClient.OnesAttachment();
            a.setUuid(attachmentUuid);
            a.setName("image.png");
            a.setMime("image/png");
            a.setSize(PNG.length);
            a.setUrl("http://ones.example/file");
            return a;
        }

        @Override
        public byte[] downloadFile(String cookie, String url) throws IOException {
            downloads.incrementAndGet();
            if (failDownload) {
                throw new IOException("模拟下载失败");
            }
            return PNG;
        }
    }

    @BeforeEach
    void setUp() {
        ones = new CountingOnes();
        store = new TicketImageStore(tempDir, ones);
    }

    @Test
    void 未命中时下载并写入缓存目录() throws IOException {
        byte[] bytes = store.getImage(COOKIE, TICKET, ATT);

        assertArrayEquals(PNG, bytes);
        Path cached = tempDir.resolve("data").resolve("ticket-images")
                .resolve(TICKET).resolve(ATT + ".png");
        assertTrue(Files.exists(cached), "缓存文件应写入 ticket-images/<工单uuid>/ 下");
        assertArrayEquals(PNG, Files.readAllBytes(cached));
        assertEquals(1, ones.downloads.get());
    }

    @Test
    void 再次调用命中缓存不再下载() throws IOException {
        store.getImage(COOKIE, TICKET, ATT);
        byte[] again = store.getImage(COOKIE, TICKET, ATT);

        assertArrayEquals(PNG, again);
        assertEquals(1, ones.downloads.get(), "第二次必须命中缓存，不得再触发下载");
    }

    @Test
    void 下载失败抛IO异常且不落缓存文件() {
        ones.failDownload = true;

        assertThrows(IOException.class, () -> store.getImage(COOKIE, TICKET, ATT));
        assertTrue(!Files.exists(tempDir.resolve("data").resolve("ticket-images")
                .resolve(TICKET)), "失败时不得留下缓存文件");
    }
}
