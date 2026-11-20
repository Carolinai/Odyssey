package org.odyssey.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * 工单图片缓存：ONES 工单图片按附件 uuid 下载后缓存在
 * <dataDir>/data/ticket-images/<工单uuid>/<附件uuid>.<ext>，随数据目录一起挂卷迁移。
 *
 * 下载链路（2026-11-13 实测）：res/attachment/{uuid}?action=download 取签名下载地址
 * → 按 url 下载二进制。签名地址有时效，只能取到后立即下载，因此缓存以「附件 uuid + mime 扩展名」
 * 命名、命中时不触网（mime 由扩展名反推的场景由调用方处理）。
 * Bean 装配见 StoreConfig（与 EnvironmentStore 等保持同一模式）。
 */
public class TicketImageStore {

    private static final Logger log = LoggerFactory.getLogger(TicketImageStore.class);

    private final Path root;
    private final OnesClient onesClient;

    /** @param dataRoot 数据目录根（{data-dir}），图片缓存在其 data/ticket-images 子目录下 */
    public TicketImageStore(Path dataRoot, OnesClient onesClient) {
        this.root = dataRoot.resolve("data").resolve("ticket-images");
        this.onesClient = onesClient;
    }

    /**
     * 取工单图片字节：缓存命中直接读文件，未命中经 ONES 下载并落盘。
     * 下载失败抛 IOException（调用方按需跳过单张图，不阻断整体任务）。
     */
    public byte[] getImage(String cookie, String ticketUuid, String attachmentUuid) throws IOException {
        Path dir = root.resolve(ticketUuid);
        Optional<Path> cached = findCached(dir, attachmentUuid);
        if (cached.isPresent()) {
            return Files.readAllBytes(cached.get());
        }

        OnesClient.OnesAttachment att = onesClient.fetchAttachment(cookie, attachmentUuid);
        byte[] bytes = onesClient.downloadFile(cookie, att.getUrl());
        // 先下载成功再落盘：失败路径不留下半截缓存文件
        Files.createDirectories(dir);
        Path target = dir.resolve(attachmentUuid + OnesClient.OnesAttachment.extOf(att.getMime()));
        Files.write(target, bytes);
        log.info("工单图片已缓存：{} {}（{} 字节）", ticketUuid, attachmentUuid, bytes.length);
        return bytes;
    }

    /** 缓存命中查找：目录内文件名为 <附件uuid>.<扩展名>，命中即返回 */
    private static Optional<Path> findCached(Path dir, String attachmentUuid) throws IOException {
        if (!Files.isDirectory(dir)) {
            return Optional.empty();
        }
        try (Stream<Path> files = Files.list(dir)) {
            String prefix = attachmentUuid + ".";
            return files.filter(p -> p.getFileName().toString().startsWith(prefix)).findFirst();
        }
    }
}
