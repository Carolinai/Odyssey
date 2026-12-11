package org.odyssey.store;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;

/**
 * 全局菜单配置存储：单文件 <dataDir>/menus.yaml（与 config.yaml 同目录、同原子写口径）。
 * 菜单为服务级共享数据（管理员经菜单管理页编辑，所有用户生效）；
 * 未配置（文件不存在）时 load() 返回 null，前端回退到内置默认菜单。
 */
public class MenuConfigStore {

    private static final Logger log = LoggerFactory.getLogger(MenuConfigStore.class);

    private final Path file;
    private final ObjectMapper mapper;

    public MenuConfigStore(Path rootDir) {
        this.file = rootDir.resolve("menus.yaml");
        this.mapper = new ObjectMapper(
                new YAMLFactory().enable(YAMLGenerator.Feature.MINIMIZE_QUOTES));
    }

    /** 读取全局菜单配置；未配置、内容为空或损坏时返回 null（按未配置处理，前端用内置默认） */
    public List<Map<String, Object>> load() {
        if (!Files.exists(file)) {
            return null;
        }
        try {
            MenuConfig config = mapper.readValue(file.toFile(), MenuConfig.class);
            return (config != null && config.getItems() != null && !config.getItems().isEmpty())
                    ? config.getItems() : null;
        } catch (IOException e) {
            // 配置文件损坏不应导致全站菜单失效：记录错误并按未配置处理
            log.error("读取全局菜单配置失败（按未配置处理）：{}", file, e);
            return null;
        }
    }

    /** 保存全局菜单配置：临时文件 + 原子移动，避免写一半被读到脏数据 */
    public void save(List<Map<String, Object>> items) {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = Files.createTempFile(file.getParent(), "odyssey-menus-", ".tmp");
            mapper.writer().writeValue(tmp.toFile(), new MenuConfig(items));
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            log.info("已保存全局菜单配置：{}", file);
        } catch (IOException e) {
            throw new UncheckedIOException("写入全局菜单配置失败：" + file, e);
        }
    }

    /** 删除全局菜单配置（所有用户回到内置默认菜单） */
    public void delete() {
        try {
            Files.deleteIfExists(file);
            log.info("已清除全局菜单配置（恢复内置默认）");
        } catch (IOException e) {
            throw new UncheckedIOException("删除全局菜单配置失败：" + file, e);
        }
    }

    /** YAML 落盘结构：{items: [...]}（items 为两级菜单结构，组节点带 children） */
    public static class MenuConfig {
        private List<Map<String, Object>> items;

        public MenuConfig() {
        }

        public MenuConfig(List<Map<String, Object>> items) {
            this.items = items;
        }

        public List<Map<String, Object>> getItems() {
            return items;
        }

        public void setItems(List<Map<String, Object>> items) {
            this.items = items;
        }
    }
}
