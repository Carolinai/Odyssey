package org.odyssey.service;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.model.AuditLog;
import org.odyssey.model.Environment;
import org.odyssey.service.CustomerImportService.ImportResult;
import org.odyssey.service.CustomerImportService.RowError;
import org.odyssey.store.AuditStore;
import org.odyssey.store.EnvironmentStore;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 客户列表数据导入服务测试：POI 在测试内构建工作簿字节（含表头 + 多行数据），
 * 覆盖 新建 / 更新（空单元格不覆盖）/ 必填缺失 / 枚举非法 / 多值拆分 / 模板预填 / 审计摘要。
 */
class CustomerImportServiceTest {

    @TempDir
    Path tempDir;

    private EnvironmentStore store;

    private AuditService audit;

    private CustomerImportService service;

    @BeforeEach
    void setUp() {
        store = new EnvironmentStore(tempDir.resolve("data"));
        audit = new AuditService(new AuditStore(tempDir.resolve("audit")));
        service = new CustomerImportService(audit);
    }

    // ===== 工具：在测试内构建工作簿字节（第 1 行固定写表头，rows 从第 2 行开始） =====

    /** 便捷构建：可变参数一行一个 String[]，每行 9 列文本，null 表示该单元格留空 */
    private byte[] workbook(String[]... rows) throws IOException {
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            Sheet sheet = wb.createSheet("客户导入");
            Row head = sheet.createRow(0);
            for (int i = 0; i < CustomerImportService.HEADERS.length; i++) {
                head.createCell(i).setCellValue(CustomerImportService.HEADERS[i]);
            }
            int r = 1;
            for (String[] cells : rows) {
                Row row = sheet.createRow(r++);
                for (int c = 0; c < cells.length; c++) {
                    if (cells[c] != null) {
                        row.createCell(c).setCellValue(cells[c]);
                    }
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            return out.toByteArray();
        }
    }

    private ImportResult importBytes(byte[] bytes) throws IOException {
        return service.importWorkbook(new ByteArrayInputStream(bytes), store, "chouhp", "测试用户");
    }

    /** 直接写一份环境 YAML（绕开 store.create 的 updatedAt 刷新），控制更新时间以验证模板预填顺序 */
    private void writeYaml(String name, String updatedAt, String customerType) throws IOException {
        Environment env = new Environment();
        env.setName(name);
        env.setUpdatedAt(updatedAt);
        env.setCustomerType(customerType);
        java.nio.file.Files.createDirectories(tempDir.resolve("data"));
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper(
                new com.fasterxml.jackson.dataformat.yaml.YAMLFactory());
        mapper.writeValue(tempDir.resolve("data").resolve(name + ".yaml").toFile(), env);
    }

    /** 全必填合法行（客户类型 SaaS、产品类型 QMS、项目状态 执行中） */
    private static String[] validRow(String name) {
        return new String[]{name, "SaaS", "v4.0", "QMS", "执行中", "chouhp", null, null, null};
    }

    // ===== 用例 =====

    @Test
    void 全必填合法行_不存在客户_新建成功_8个字段落库() throws IOException {
        byte[] bytes = workbook(
                validRow("新客户甲"),
                new String[]{"新客户乙", "OP", "v5", "QMS、DMS", "未启动", "zhangsan", "release/a", "lisi", "wangwu"});

        ImportResult result = importBytes(bytes);

        assertEquals(2, result.getSuccess());
        assertEquals(0, result.getFail());
        assertTrue(result.getErrors().isEmpty());

        Environment first = store.get("新客户甲");
        assertEquals("SaaS", first.getCustomerType());
        assertEquals("v4.0", first.getDeployVersion());
        assertEquals(Collections.singletonList("QMS"), first.getProductType());
        assertEquals("执行中", first.getProjectStatus());
        assertEquals("chouhp", first.getProjectManager());
        assertNull(first.getProjectBranch()); // 选填留空 → null
        assertNull(first.getDevOwner());
        assertNull(first.getReleasePlanOwner());

        Environment second = store.get("新客户乙");
        assertEquals(Arrays.asList("QMS", "DMS"), second.getProductType());
        assertEquals("release/a", second.getProjectBranch());
        assertEquals("lisi", second.getDevOwner());
        assertEquals("wangwu", second.getReleasePlanOwner());
    }

    @Test
    void 已存在客户_更新非空字段_空白单元格不覆盖已有值() throws IOException {
        // 预置一个已有客户：环境块/别名等导入不涉及的数据也应保留
        Environment existing = new Environment();
        existing.setName("老客户");
        existing.setCustomerType("OP");
        existing.setDeployVersion("v1");
        existing.setProductType(Arrays.asList("TMS"));
        existing.setProjectStatus("执行中");
        existing.setProjectManager("zhangsan");
        existing.setProjectBranch("release/old");
        // 导入不涉及的字段
        existing.setCreatedAt("2026-01-01 10:00");
        store.create(existing);

        // 项目分支单元格留空 → 不覆盖 release/old；其余非空字段覆盖
        byte[] bytes = workbook(new String[]{"老客户", "SaaS", "v4.0", "QMS、TMS", "售后", "chouhp", null, "lisi", null});
        ImportResult result = importBytes(bytes);

        assertEquals(1, result.getSuccess());
        Environment after = store.get("老客户");
        assertEquals("SaaS", after.getCustomerType());
        assertEquals("v4.0", after.getDeployVersion());
        assertEquals(Arrays.asList("QMS", "TMS"), after.getProductType());
        assertEquals("售后", after.getProjectStatus());
        assertEquals("chouhp", after.getProjectManager());
        assertEquals("release/old", after.getProjectBranch()); // 空单元格不覆盖
        assertEquals("lisi", after.getDevOwner());
        assertNull(after.getReleasePlanOwner());
        assertEquals("2026-01-01 10:00", after.getCreatedAt()); // 存储层保留原创建时间
    }

    @Test
    void 缺必填项_整行跳过_报实际行号与字段名() throws IOException {
        // 第 2 行缺客户类型、第 3 行缺客户名称与项目经理（Excel 实际行号含表头偏移）
        byte[] bytes = workbook(
                new String[]{"缺类型", null, "v4", "QMS", "执行中", "chouhp", null, null, null},
                new String[]{null, "SaaS", null, null, null, null, null, null, null});

        ImportResult result = importBytes(bytes);

        assertEquals(0, result.getSuccess());
        assertEquals(2, result.getFail());
        // 第 2 行：客户类型必填缺失
        RowError row2 = result.getErrors().stream()
                .filter(e -> e.getRow() == 2).findFirst().orElseThrow();
        assertEquals("客户类型", row2.getField());
        assertEquals("必填项缺失", row2.getReason());
        // 第 3 行：客户名称、部署版本、产品类型、项目状态、项目经理各一条
        List<RowError> row3 = result.getErrors().stream()
                .filter(e -> e.getRow() == 3).collect(java.util.stream.Collectors.toList());
        assertEquals(5, row3.size());
        assertTrue(row3.stream().anyMatch(e -> "客户名称".equals(e.getField())));
        assertTrue(row3.stream().anyMatch(e -> "项目经理".equals(e.getField())));
        // 失败行不落库
        assertTrue(!store.exists("缺类型"));
    }

    @Test
    void 枚举取值不合法_报字段与原因_整行跳过() throws IOException {
        byte[] bytes = workbook(
                new String[]{"枚举客户", "私有化", "v4", "QMS、OA", "已上线", "chouhp", null, null, null});

        ImportResult result = importBytes(bytes);

        assertEquals(0, result.getSuccess());
        assertEquals(1, result.getFail());
        assertTrue(result.getErrors().stream()
                .anyMatch(e -> "客户类型".equals(e.getField()) && e.getReason().contains("SaaS")));
        assertTrue(result.getErrors().stream()
                .anyMatch(e -> "产品类型".equals(e.getField()) && e.getReason().contains("OA")));
        assertTrue(result.getErrors().stream()
                .anyMatch(e -> "项目状态".equals(e.getField()) && e.getReason().contains("执行中")));
        assertTrue(!store.exists("枚举客户"));
    }

    @Test
    void 产品类型多值_顿号逗号换行均可分隔_去重保序() throws IOException {
        byte[] bytes = workbook(
                new String[]{"多值客户", "SaaS", "v4", "QMS，DMS、TMS\nQMS", "执行中", "chouhp", null, null, null});

        ImportResult result = importBytes(bytes);

        assertEquals(1, result.getSuccess());
        assertEquals(Arrays.asList("QMS", "DMS", "TMS"), store.get("多值客户").getProductType());
    }

    @Test
    void 空行静默跳过_不算失败() throws IOException {
        // POI 创建但全部留空的行（中间空行 + 尾部不存在的行号不触发）
        byte[] bytes = workbook(
                validRow("空行客户"),
                new String[]{null, null, null, null, null, null, null, null, null});

        ImportResult result = importBytes(bytes);

        assertEquals(1, result.getSuccess());
        assertEquals(0, result.getFail());
    }

    @Test
    void 只有客户名称的行_静默跳过_不计结果() throws IOException {
        // 模板预填「待补录」行的场景：只留了预填名称、其余 8 字段未填 → 静默跳过，
        // 不计成功也不进失败明细；同批的正常行照常导入
        byte[] bytes = workbook(
                new String[]{"仅名称客户", null, null, null, null, null, null, null, null},
                validRow("正常客户"));

        ImportResult result = importBytes(bytes);

        assertEquals(1, result.getSuccess());
        assertEquals(0, result.getFail());
        assertTrue(result.getErrors().isEmpty());
        assertTrue(!store.exists("仅名称客户"));
        assertTrue(store.exists("正常客户"));
    }

    @Test
    void 审计_每个客户一条摘要记录_事件按新建或修改() throws IOException {
        // 一行新建 + 一行更新同一个客户 → 两条审计（新增、修改）
        byte[] bytes = workbook(validRow("审计客户"));
        importBytes(bytes);
        byte[] bytes2 = workbook(new String[]{"审计客户", "OP", "v5", "DMS", "售后", "chouhp", null, null, null});
        importBytes(bytes2);

        List<AuditLog> logs = audit.list(null);
        assertEquals(2, logs.size());
        AuditLog first = logs.get(1); // list 倒序返回，最后一条是最早的
        assertEquals("新增", first.getEvent());
        assertEquals("审计客户", first.getTargetName());
        assertEquals("导入", first.getModule());
        // 新建也只写非空单元格：类型/版本/产品/状态/经理 = 5 个（选填 3 列留空不写、不计）
        assertEquals("导入 5 个字段", first.getDescription());
        assertEquals("chouhp", first.getUser());
        assertEquals("测试用户", first.getUserName());
        AuditLog second = logs.get(0);
        assertEquals("修改", second.getEvent());
        // 更新只计实际变化的字段：类型/版本/产品/状态 = 4（项目经理 chouhp 与库中相同，跳过不计）
        assertEquals("导入 4 个字段", second.getDescription());
    }

    @Test
    void 模板_必填列表头红字_普通列黑字_首列预填未填四期字段的客户() throws IOException {
        // 预置三个客户：甲乙没填过四期字段（customer_type 为空），丙填过；
        // updatedAt 乙 > 甲（倒序时乙在前）。
        // 注意：store.create() 会无条件刷新 updatedAt，无法自定时间 → 直接写 YAML 文件
        writeYaml("甲客户", "2026-01-01 10:00", null);
        writeYaml("乙客户", "2026-02-01 10:00", null);
        writeYaml("丙客户", "2026-03-01 10:00", "SaaS");

        byte[] bytes = service.buildTemplate(store.list());

        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            Sheet sheet = wb.getSheetAt(0);
            // 表头：9 列文案
            Row head = sheet.getRow(0);
            for (int i = 0; i < CustomerImportService.HEADERS.length; i++) {
                assertEquals(CustomerImportService.HEADERS[i], head.getCell(i).getStringCellValue());
            }
            // 必填列（0-5）红字（IndexedColors.RED = 10）、选填列（6-8）默认黑字：
            // XSSFFont 未设色时 getColor() 返回 IndexedColors.BLACK（=8，调色板 8 为 BLACK），不是 0
            for (int i = 0; i < CustomerImportService.HEADERS.length; i++) {
                XSSFCellStyle style = (XSSFCellStyle) head.getCell(i).getCellStyle();
                short color = style.getFont().getColor();
                if (i < 6) {
                    assertEquals((short) IndexedColors.RED.getIndex(), color, "第 " + i + " 列应为红字");
                } else {
                    assertEquals((short) IndexedColors.BLACK.getIndex(), color, "第 " + i + " 列应为黑字");
                }
            }
            // 预填行：只有甲乙（customer_type 为空），丙已填写四期字段不预填；按 updatedAt 倒序乙在前
            assertEquals("乙客户", sheet.getRow(1).getCell(0).getStringCellValue());
            assertEquals("甲客户", sheet.getRow(2).getCell(0).getStringCellValue());
            assertNull(sheet.getRow(1).getCell(1));
            assertNull(sheet.getRow(2).getCell(8));
            // 夹具推导：预填集合 = {乙(02-01,空), 甲(01-01,空)}，丙(SaaS)排除；
            // sheet 共 3 行 = 表头 + 2 预填，getLastRowNum() 为 0 基最后一行下标 = 2（无多余行）
            assertEquals(2, sheet.getLastRowNum());
        }
    }

    /** 写入与模板一致的 9 列表头（供自定义单元格类型的用例使用） */
    private static void standardHead(Sheet sheet) {
        Row head = sheet.createRow(0);
        for (int i = 0; i < CustomerImportService.HEADERS.length; i++) {
            head.createCell(i).setCellValue(CustomerImportService.HEADERS[i]);
        }
    }

    @Test
    void 表头不匹配_返回文件级错误_不导入任何行() throws IOException {
        byte[] bytes;
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            Sheet sheet = wb.createSheet("客户导入");
            // 表头少一列（旧版/错版模板）
            Row head = sheet.createRow(0);
            for (int i = 0; i < CustomerImportService.HEADERS.length - 1; i++) {
                head.createCell(i).setCellValue(CustomerImportService.HEADERS[i]);
            }
            Row data = sheet.createRow(1);
            data.createCell(0).setCellValue("不应导入的客户");
            data.createCell(1).setCellValue("SaaS");
            data.createCell(2).setCellValue("v4");
            data.createCell(3).setCellValue("QMS");
            data.createCell(4).setCellValue("执行中");
            data.createCell(5).setCellValue("chouhp");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            bytes = out.toByteArray();
        }

        ImportResult result = importBytes(bytes);

        assertEquals("模板表头不匹配，请下载最新模板", result.getFileError());
        assertEquals(0, result.getSuccess());
        assertEquals(0, result.getFail());
        assertTrue(!store.exists("不应导入的客户"));
    }

    @Test
    void 公式单元格_取缓存计算结果_不落公式串() throws IOException {
        byte[] bytes;
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            Sheet sheet = wb.createSheet("客户导入");
            standardHead(sheet);
            Row data = sheet.createRow(1);
            data.createCell(0).setCellValue("公式客户");
            data.createCell(1).setCellValue("SaaS");
            data.createCell(2).setCellValue("v4");
            data.createCell(3).setCellValue("QMS");
            data.createCell(4).setCellValue("执行中");
            data.createCell(5).setCellFormula("1+2"); // 项目经理列填公式，应取计算结果 3 而非 "1+2"
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            bytes = out.toByteArray();
        }

        ImportResult result = importBytes(bytes);

        assertEquals(1, result.getSuccess());
        assertEquals("3", store.get("公式客户").getProjectManager());
    }

    @Test
    void 日期格式单元格_按显示日期输出_不落序列号() throws IOException {
        byte[] bytes;
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            Sheet sheet = wb.createSheet("客户导入");
            standardHead(sheet);
            Row data = sheet.createRow(1);
            data.createCell(0).setCellValue("日期客户");
            data.createCell(1).setCellValue("SaaS");
            Cell ver = data.createCell(2);
            java.util.Calendar cal = java.util.Calendar.getInstance();
            cal.clear();
            cal.set(2026, java.util.Calendar.JANUARY, 2);
            ver.setCellValue(cal.getTime());
            CellStyle dateStyle = wb.createCellStyle();
            dateStyle.setDataFormat(wb.createDataFormat().getFormat("yyyy-mm-dd"));
            ver.setCellStyle(dateStyle);
            data.createCell(3).setCellValue("QMS");
            data.createCell(4).setCellValue("执行中");
            data.createCell(5).setCellValue("chouhp");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            bytes = out.toByteArray();
        }

        ImportResult result = importBytes(bytes);

        assertEquals(1, result.getSuccess());
        // 日期显示值而非 Excel 序列号（如 46018）
        assertTrue(store.get("日期客户").getDeployVersion().startsWith("2026-01-02"),
                "部署版本应为日期文本，实际=" + store.get("日期客户").getDeployVersion());
    }

    @Test
    void 无变化导入行_不刷新库_不记审计() throws IOException {
        byte[] bytes = workbook(validRow("无变化客户"));
        importBytes(bytes);
        Environment before = store.get("无变化客户");
        int logsAfterCreate = audit.list(null).size();

        // 同一份数据再导一次：全部字段与库中相同 → 不写库、不审计，仍计成功
        ImportResult result = importBytes(bytes);

        assertEquals(1, result.getSuccess());
        assertEquals(0, result.getFail());
        Environment after = store.get("无变化客户");
        assertEquals(before.getCreatedAt(), after.getCreatedAt());
        assertEquals(before.getUpdatedAt(), after.getUpdatedAt()); // 未刷新 updatedAt
        // 与详情页「无变更不产生记录」口径一致：只有新建那一条，无第二条「修改」
        assertEquals(logsAfterCreate, audit.list(null).size());
        assertEquals(1, audit.list(null).size());
    }
}
