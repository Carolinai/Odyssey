package org.odyssey.store.kb;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 知识库元数据存储测试（AI 知识库 B1 Task 4）：TempDir 真实 SQLite（参照 ChatStoreTest 模式）。
 * 覆盖：文件夹 CRUD 与校验（重名/非法字符/超长/层级超 3）、级联删除（含子树文档与切片）、
 * 文档默认值与状态机流转、内容哈希查重、同名排除自身、版本推进、切片元数据替换与读取。
 */
class KbStoreTest {

    @TempDir
    Path tempDir;

    private KbFolderStore folderStore;
    private KbDocumentStore docStore;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("odyssey.db"));
        jdbc = new JdbcTemplate(ds);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        docStore = new KbDocumentStore(jdbc, tx);
        folderStore = new KbFolderStore(jdbc, docStore, tx);
    }

    /** 建一个根级文件夹，返回 folderId */
    private String rootFolder(String name) {
        return folderStore.create(name, null, "tester");
    }

    // ========== 文件夹 ==========

    @Test
    void 建文件夹并读取_字段齐全且默认值正确() {
        String id = rootFolder("运维手册");

        Map<String, Object> folder = folderStore.get(id);
        assertNotNull(folder, "建后可按 id 定位");
        assertEquals("运维手册", folder.get("name"));
        assertNull(folder.get("parentId"), "根级文件夹 parent_id 为空");
        assertEquals("tester", folder.get("ownerId"));
        assertEquals(0, ((Number) folder.get("docCount")).intValue(), "新建文件夹文档数为 0");
        assertNotNull(folder.get("createdAt"), "创建时间自动写入");
        assertNotNull(folder.get("updatedAt"), "更新时间自动写入");

        // 全量列表与根级子列表都能看到
        assertEquals(1, folderStore.list().size());
        assertEquals(1, folderStore.listChildren(null).size());
        assertEquals(0, folderStore.listChildren(id).size());
    }

    @Test
    void 子文件夹_挂在父级下且listChildren可查() {
        String root = rootFolder("客户资料");
        String child = folderStore.create("某某银行", root, "tester");

        Map<String, Object> loaded = folderStore.get(child);
        assertEquals(root, loaded.get("parentId"));
        assertEquals(1, folderStore.listChildren(root).size(), "父级下能列出子文件夹");
        assertEquals(1, folderStore.listChildren(null).size(), "根级子列表只含根文件夹");
    }

    @Test
    void 同级重名_拒绝且不同级允许() {
        String root = rootFolder("客户资料");
        folderStore.create("某某银行", root, "tester");

        // 同父级重名 → 拒绝
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> folderStore.create("某某银行", root, "tester"));
        assertTrue(e.getMessage().contains("已存在"), "重名拒绝消息应说明已存在");

        // 根级同名也拒绝（同在根层）
        assertThrows(IllegalArgumentException.class, () -> rootFolder("客户资料"));

        // 不同父级同名 → 允许
        String other = rootFolder("另一组资料");
        String ok = folderStore.create("某某银行", other, "tester");
        assertNotNull(folderStore.get(ok));
    }

    @Test
    void 非法字符与空名超长名_拒绝() {
        // 非法字符逐一覆盖（PRD：/ \ : * ? " < > |）
        for (String bad : Arrays.asList("a/b", "a\\b", "a:b", "a*b", "a?b", "a\"b", "a<b", "a>b", "a|b")) {
            assertThrows(IllegalArgumentException.class, () -> rootFolder(bad),
                    "非法字符应拒绝：" + bad);
        }
        // 空名
        assertThrows(IllegalArgumentException.class, () -> rootFolder("  "));
        assertThrows(IllegalArgumentException.class, () -> folderStore.create(null, null, "tester"));
        // 超长（51 字）
        String tooLong = new String(new char[51]).replace('\0', '长');
        assertThrows(IllegalArgumentException.class, () -> rootFolder(tooLong));
        // 恰好 50 字允许
        String ok = new String(new char[50]).replace('\0', '名');
        assertNotNull(folderStore.get(rootFolder(ok)));
    }

    @Test
    void 层级超过3层_拒绝且3层内允许() {
        String l1 = rootFolder("第一层");
        String l2 = folderStore.create("第二层", l1, "tester");
        String l3 = folderStore.create("第三层", l2, "tester");
        assertNotNull(folderStore.get(l3), "三层链应允许");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> folderStore.create("第四层", l3, "tester"));
        assertTrue(e.getMessage().contains("层级"), "超层拒绝消息应说明层级");

        // 不存在的上级同样拒绝
        assertThrows(IllegalArgumentException.class,
                () -> folderStore.create("孤儿层", "fld_notexist", "tester"));
    }

    @Test
    void 重命名_生效且同级重名拒绝() {
        String root = rootFolder("客户资料");
        String a = folderStore.create("旧名", root, "tester");
        folderStore.create("占位", root, "tester");

        // 改成同级已有名 → 拒绝
        assertThrows(IllegalArgumentException.class, () -> folderStore.rename(a, "占位"));
        // 改成自己的名字（排除自身后无冲突）→ 允许
        folderStore.rename(a, "旧名");
        // 正常改名 → 生效
        folderStore.rename(a, "新名");
        assertEquals("新名", folderStore.get(a).get("name"));
        // 不存在的文件夹 → 拒绝
        assertThrows(IllegalArgumentException.class, () -> folderStore.rename("fld_none", "x"));
    }

    @Test
    void 删除文件夹_级联删子树文档与切片并返回docId列表() {
        String root = rootFolder("待删除");
        String sub = folderStore.create("子文件夹", root, "tester");

        String d1 = docStore.create(root, "手册.pdf", "pdf", 100, "hash-a", "tester");
        String d2 = docStore.create(sub, "截图.png", "png", 200, "hash-b", "tester");
        docStore.replaceChunkMeta(d1, Arrays.asList(
                new KbChunkMeta(1, "第一页文本", "page", "1", false),
                new KbChunkMeta(2, "第二页文本", "page", "2", false)));
        docStore.replaceChunkMeta(d2, Arrays.asList(
                new KbChunkMeta(1, "OCR 文本", "ocr_block", "块1", true)));

        List<KbFolderStore.DeletedDoc> deleted = folderStore.delete(root);
        assertEquals(2, deleted.size(), "应返回子树全部 docId");
        assertTrue(deleted.stream().anyMatch(d -> d.getDocId().equals(d1) && d.getFolderId().equals(root)));
        assertTrue(deleted.stream().anyMatch(d -> d.getDocId().equals(d2) && d.getFolderId().equals(sub)));

        // 文件夹全没了
        assertNull(folderStore.get(root));
        assertNull(folderStore.get(sub));
        assertEquals(0, folderStore.list().size());
        // 文档与切片元数据级联删除
        assertNull(docStore.get(d1));
        assertNull(docStore.get(d2));
        assertTrue(docStore.listChunkMeta(d1).isEmpty(), "文档删除后切片元数据应清空");
        assertTrue(docStore.listChunkMeta(d2).isEmpty());
        // 不存在的文件夹删除 → 拒绝
        assertThrows(IllegalArgumentException.class, () -> folderStore.delete("fld_none"));
    }

    @Test
    void countDocs_随文档增删实时变化() {
        String root = rootFolder("计数");
        assertEquals(0, folderStore.countDocs(root));

        String d1 = docStore.create(root, "a.pdf", "pdf", 1, "h1", "tester");
        String d2 = docStore.create(root, "b.md", "md", 2, "h2", "tester");
        assertEquals(2, folderStore.countDocs(root));
        assertEquals(2, ((Number) folderStore.get(root).get("docCount")).intValue(),
                "kb_folder.doc_count 快照列同步维护");

        docStore.delete(d1);
        assertEquals(1, folderStore.countDocs(root));
        assertEquals(1, ((Number) folderStore.get(root).get("docCount")).intValue());
    }

    // ========== 文档 ==========

    @Test
    void 建文档_默认值正确且listByFolder可查() {
        String root = rootFolder("文档区");
        String docId = docStore.create(root, "运维手册.pdf", "pdf", 1024, "abc123", "tester");

        Map<String, Object> doc = docStore.get(docId);
        assertNotNull(doc);
        assertEquals("运维手册.pdf", doc.get("fileName"));
        assertEquals(root, doc.get("folderId"));
        assertEquals("pdf", doc.get("fileType"));
        assertEquals(1024L, ((Number) doc.get("fileSize")).longValue());
        assertEquals("abc123", doc.get("contentHash"));
        assertEquals(KbDocumentStore.STATUS_PENDING, doc.get("parseStatus"), "默认待解析");
        assertEquals(0, ((Number) doc.get("chunkCount")).intValue(), "默认 chunk_count=0");
        assertEquals(1, ((Number) doc.get("version")).intValue(), "默认 version=1");
        assertEquals("manual", doc.get("sourceType"), "默认手动上传");
        assertNull(doc.get("parseError"));
        assertNull(doc.get("visionSummary"));

        assertEquals(1, docStore.listByFolder(root).size());
        assertEquals(docId, docStore.listByFolder(root).get(0).get("docId"));

        // chat_image 全参入口：来源字段落库
        String imgId = docStore.create(root, "报警截图.png", "png", 2048, "def456", "tester",
                "chat_image", "msg_001", "图中为 CPU 监控截图");
        Map<String, Object> img = docStore.get(imgId);
        assertEquals("chat_image", img.get("sourceType"));
        assertEquals("msg_001", img.get("sourceMessageId"));
        assertEquals("图中为 CPU 监控截图", img.get("visionSummary"));

        // chat_image 缺来源消息 id（PRD 5.2 必填）→ 拒绝
        assertThrows(IllegalArgumentException.class,
                () -> docStore.create(root, "缺消息id.png", "png", 1, "h2", "tester",
                        "chat_image", null, "摘要"));
        assertThrows(IllegalArgumentException.class,
                () -> docStore.create(root, "空消息id.png", "png", 1, "h3", "tester",
                        "chat_image", "  ", null));
        // manual 传来源消息 id 无意义但允许（向后兼容，不校验）

        // 文件夹不存在 → 拒绝
        assertThrows(IllegalArgumentException.class,
                () -> docStore.create("fld_none", "x.pdf", "pdf", 1, "h", "tester"));
        // 空文件名 → 拒绝
        assertThrows(IllegalArgumentException.class,
                () -> docStore.create(root, " ", "pdf", 1, "h", "tester"));
    }

    @Test
    void markStatus状态机流转_全路径覆盖() {
        String root = rootFolder("状态机");
        String docId = docStore.create(root, "手册.pdf", "pdf", 10, "h", "tester");

        // 待解析 → 解析中
        docStore.markStatus(docId, KbDocumentStore.STATUS_PARSING, null, 0);
        assertEquals(KbDocumentStore.STATUS_PARSING, docStore.get(docId).get("parseStatus"));

        // → 可检索（写 chunk_count）
        docStore.markStatus(docId, KbDocumentStore.STATUS_READY, null, 7);
        Map<String, Object> ready = docStore.get(docId);
        assertEquals(KbDocumentStore.STATUS_READY, ready.get("parseStatus"));
        assertEquals(7, ((Number) ready.get("chunkCount")).intValue());
        assertNull(ready.get("parseError"));

        // → 解析失败（写 parse_error）
        docStore.markStatus(docId, KbDocumentStore.STATUS_FAILED, "EX-05:格式不支持", 0);
        Map<String, Object> failed = docStore.get(docId);
        assertEquals(KbDocumentStore.STATUS_FAILED, failed.get("parseStatus"));
        assertEquals("EX-05:格式不支持", failed.get("parseError"));
        assertEquals(0, ((Number) failed.get("chunkCount")).intValue());

        // 解析失败但未提供失败原因（PRD 5.2 parse_error 必填）→ 拒绝，且状态不被误改
        assertThrows(IllegalArgumentException.class,
                () -> docStore.markStatus(docId, KbDocumentStore.STATUS_FAILED, null, 0));
        assertThrows(IllegalArgumentException.class,
                () -> docStore.markStatus(docId, KbDocumentStore.STATUS_FAILED, "  ", 0));
        assertEquals(KbDocumentStore.STATUS_FAILED, docStore.get(docId).get("parseStatus"),
                "拒绝后状态保持原值");

        // → 低质量解析
        docStore.markStatus(docId, KbDocumentStore.STATUS_LOW_QUALITY, null, 3);
        assertEquals(KbDocumentStore.STATUS_LOW_QUALITY, docStore.get(docId).get("parseStatus"));

        // 未知状态 → 拒绝
        assertThrows(IllegalArgumentException.class,
                () -> docStore.markStatus(docId, "乱写的", null, 0));
        // 文档不存在 → 拒绝
        assertThrows(IllegalArgumentException.class,
                () -> docStore.markStatus("doc_none", KbDocumentStore.STATUS_READY, null, 0));
    }

    @Test
    void findByContentHash_命中与未命中按文件夹隔离() {
        String f1 = rootFolder("哈希一");
        String f2 = rootFolder("哈希二");
        String d1 = docStore.create(f1, "a.pdf", "pdf", 10, "samehash", "tester");

        // 同文件夹同哈希 → 命中
        assertEquals(d1, docStore.findByContentHash(f1, "samehash"));
        // 同文件夹不同哈希 → 未命中
        assertNull(docStore.findByContentHash(f1, "otherhash"));
        // 同哈希但另一文件夹 → 未命中（查重范围限定文件夹内）
        assertNull(docStore.findByContentHash(f2, "samehash"));
    }

    @Test
    void findSameName_命中且可排除自身() {
        String root = rootFolder("同名");
        String d1 = docStore.create(root, "手册.pdf", "pdf", 10, "h1", "tester");
        docStore.create(root, "其他.pdf", "pdf", 10, "h2", "tester");

        // 同名命中
        String hit = docStore.findSameName(root, "手册.pdf", null);
        assertEquals(d1, hit);
        // 排除自身后 → 无同名
        assertNull(docStore.findSameName(root, "手册.pdf", d1));
        // 不存在同名
        assertNull(docStore.findSameName(root, "不存在.pdf", null));
    }

    @Test
    void 同名替换_version推进() {
        String root = rootFolder("版本");
        String docId = docStore.create(root, "手册.pdf", "pdf", 10, "h1", "tester");
        assertEquals(1, ((Number) docStore.get(docId).get("version")).intValue());

        int v2 = docStore.incrementVersion(docId);
        assertEquals(2, v2);
        assertEquals(2, ((Number) docStore.get(docId).get("version")).intValue());

        // 再推一次 → 3
        assertEquals(3, docStore.incrementVersion(docId));
        // 文档不存在 → 拒绝
        assertThrows(IllegalArgumentException.class, () -> docStore.incrementVersion("doc_none"));
    }

    @Test
    void 切片元数据_全量替换与按seq读取() {
        String root = rootFolder("切片");
        String docId = docStore.create(root, "报表.xlsx", "xlsx", 10, "h", "tester");

        docStore.replaceChunkMeta(docId, Arrays.asList(
                new KbChunkMeta(1, "Sheet1 首行数据", "sheet_row", "Sheet1-1", false),
                new KbChunkMeta(2, "截图里的告警文字", "ocr_block", "块2", true)));
        docStore.replaceChunkMeta(docId, Arrays.asList(
                new KbChunkMeta(1, "重解析后的唯一切片", "page", "1", false)));

        List<KbChunkMeta> chunks = docStore.listChunkMeta(docId);
        assertEquals(1, chunks.size(), "全量替换应覆盖旧切片，不残留");
        KbChunkMeta c = chunks.get(0);
        assertEquals(1, c.getSeq());
        assertEquals("重解析后的唯一切片", c.getText());
        assertEquals("page", c.getLocatorType());
        assertEquals("1", c.getLocator());
        assertFalse(c.isOcrFlag());
        // chunk_id 生成规则 = doc_id + ":" + seq
        assertEquals(docId + ":1", KbChunkMeta.chunkId(docId, c.getSeq()));

        // 多片按 seq 升序返回，ocr_flag 正确还原
        docStore.replaceChunkMeta(docId, Arrays.asList(
                new KbChunkMeta(2, "第二片", "page", "2", false),
                new KbChunkMeta(1, "OCR 文本", "ocr_block", "块1", true)));
        chunks = docStore.listChunkMeta(docId);
        assertEquals(2, chunks.size());
        assertEquals(1, chunks.get(0).getSeq());
        assertEquals(2, chunks.get(1).getSeq());
        assertTrue(chunks.get(0).isOcrFlag(), "ocr_flag 应正确还原为 true");
    }

    @Test
    void 删除文档_级联切片并返回文件相对路径() {
        String root = rootFolder("删除");
        String docId = docStore.create(root, "手册.pdf", "pdf", 10, "h", "tester");
        docStore.replaceChunkMeta(docId, Arrays.asList(
                new KbChunkMeta(1, "文本", "page", "1", false)));

        String path = docStore.delete(docId);
        assertEquals("kb/" + root + "/" + docId + "/", path, "返回原始文件相对路径供调用方删文件");

        assertNull(docStore.get(docId), "文档记录删除");
        assertTrue(docStore.listChunkMeta(docId).isEmpty(), "切片元数据级联删除");
        assertEquals(0, folderStore.countDocs(root), "文件夹计数同步回退");
        // 文档不存在 → 拒绝
        assertThrows(IllegalArgumentException.class, () -> docStore.delete("doc_none"));
    }

    @Test
    void 建表初始化_重复执行幂等() {
        // 先造数据（每个用例各是新 TempDir 新库），再重跑 initializer 验证不丢数据
        String root = rootFolder("幂等");
        String docId = docStore.create(root, "a.pdf", "pdf", 1, "h", "tester");
        docStore.replaceChunkMeta(docId, Arrays.asList(
                new KbChunkMeta(1, "切片文本", "page", "1", false)));

        // Store 构造器已各跑一次 ensureTables，再跑一遍不抛异常、数据不丢
        new KbSchemaInitializer(jdbc).ensureTables();
        assertEquals(1, folderStore.list().size(), "幂等建表不丢文件夹数据");
        assertEquals(1, folderStore.countDocs(root), "幂等建表不丢文档数据");
        assertEquals(1, docStore.listChunkMeta(docId).size(), "幂等建表不丢切片数据");
    }
}
