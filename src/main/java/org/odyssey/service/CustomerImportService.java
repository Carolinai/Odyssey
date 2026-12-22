package org.odyssey.service;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.FormulaEvaluator;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.odyssey.model.Environment;
import org.odyssey.store.EnvironmentStore;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 客户列表数据导入服务（四期工程新增的 9 个字段，其中第 1 列为客户名称主键）。
 * 职责：
 * 1. 生成 .xlsx 导入模板：9 列表头（必填列红字），第一列预填「未填写过四期字段」的客户名称
 *    （customer_type 为空），按更新时间倒序（store.list() 的返回顺序即 updatedAt 倒序）；
 * 2. 解析上传的工作簿：逐行校验 → 已存在客户更新 / 不存在新建（走 EnvironmentStore），
 *    每个客户记一条审计摘要（不逐字段审计）。
 * 失败行整行跳过，不部分写入。
 */
@Service
public class CustomerImportService {

    /** 列序与表头文案（前端表格列序一致）：必填列见 REQUIRED_COLS */
    public static final String[] HEADERS = {
            "客户名称", "客户类型", "部署版本", "产品类型", "项目状态",
            "项目经理", "项目分支", "开发负责人", "发布计划负责人"
    };

    /** 必填列下标（表头红字展示；导入时缺失即整行失败） */
    static final Set<Integer> REQUIRED_COLS = new LinkedHashSet<>(Arrays.asList(0, 1, 2, 3, 4, 5));

    /** 枚举候选：与前端筛选条/详情页选项一致 */
    static final List<String> CUSTOMER_TYPES = Arrays.asList("SaaS", "OP");
    static final List<String> PRODUCT_TYPES = Arrays.asList("QMS", "DMS", "TMS");
    static final List<String> PROJECT_STATUSES = Arrays.asList("未启动", "执行中", "售后", "已作废");

    /** 客户名非法字符（与 EnvironmentStore 的文件名规则一致：\ / : * ? " < > | 及空白），
     *  提前拦截转为行级失败，避免落到存储层抛 500 */
    private static final java.util.regex.Pattern INVALID_NAME =
            java.util.regex.Pattern.compile("[\\\\/:*?\"<>|\\s]");

    /** 审计服务：导入成功后按客户记一条摘要日志 */
    private final AuditService auditService;

    public CustomerImportService(AuditService auditService) {
        this.auditService = auditService;
    }

    /** 模板 sheet 名 */
    private static final String SHEET_NAME = "客户导入";

    /** 单元格取值器：公式单元格取缓存计算结果（配合导入前预计算），绝不落公式串 */
    private static final DataFormatter FORMATTER = new DataFormatter();

    // ===== 模板生成 =====

    /**
     * 生成导入模板工作簿字节。
     * @param customers 全量客户（期望传入 store.list()：已按 updatedAt 倒序）
     */
    public byte[] buildTemplate(List<Environment> customers) {
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            Sheet sheet = wb.createSheet(SHEET_NAME);

            // 必填列表头红字加粗，普通列黑字加粗
            Font redBold = wb.createFont();
            redBold.setBold(true);
            redBold.setColor(IndexedColors.RED.getIndex());
            Font blackBold = wb.createFont();
            blackBold.setBold(true);
            CellStyle redStyle = wb.createCellStyle();
            redStyle.setFont(redBold);
            CellStyle blackStyle = wb.createCellStyle();
            blackStyle.setFont(blackBold);

            // 表头行（Excel 第 1 行）
            Row head = sheet.createRow(0);
            for (int i = 0; i < HEADERS.length; i++) {
                Cell cell = head.createCell(i);
                cell.setCellValue(HEADERS[i]);
                cell.setCellStyle(REQUIRED_COLS.contains(i) ? redStyle : blackStyle);
                // 列宽按表头字数粗调（中文一个字约 2 个字符宽度）
                sheet.setColumnWidth(i, (HEADERS[i].length() * 2 + 4) * 256);
            }

            // 预填：没填写过四期字段（customer_type 为空）的客户，仅填第一列客户名称；
            // 已填写（customer_type 非空）的客户不预填；
            // customers 已按 updatedAt 倒序，直接顺序写入即满足「按编辑时间倒序」
            int rowIdx = 1;
            for (Environment env : customers) {
                if (env == null || env.getName() == null || !isBlank(env.getCustomerType())) {
                    continue;
                }
                Row row = sheet.createRow(rowIdx++);
                row.createCell(0).setCellValue(env.getName());
            }

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException("生成导入模板失败", e);
        }
    }

    // ===== 导入解析 =====

    /**
     * 解析并导入工作簿。
     * @param in 上传的 .xlsx 输入流
     * @param store 环境存储（create/update 落库）
     * @param user 操作人账号（审计用）
     * @param userName 操作人显示名（审计用）
     */
    public ImportResult importWorkbook(InputStream in, EnvironmentStore store,
                                       String user, String userName) throws IOException {
        ImportResult result = new ImportResult();
        try (XSSFWorkbook wb = new XSSFWorkbook(in)) {
            // 表头校验：第 1 行必须与预期 9 列完全一致，防止旧版/错版模板整文件误导入
            Sheet sheet = wb.getSheetAt(0);
            Row head = sheet.getRow(0);
            if (head == null || !headerMatches(head)) {
                result.setFileError("模板表头不匹配，请下载最新模板");
                return result;
            }
            // 公式求值器：公式单元格走 formatCellValue(cell, evaluator) 现算取值，
            // 不依赖缓存值（用户程序生成的 xlsx 常只有公式、无缓存结果）；非法公式按空文本兜底
            FormulaEvaluator evaluator = wb.getCreationHelper().createFormulaEvaluator();
            // 数据行从 Excel 第 2 行开始（第 1 行为表头）；行号按 Excel 实际行号（含表头偏移）报错
            for (int r = 1; r <= sheet.getLastRowNum(); r++) {
                Row row = sheet.getRow(r);
                if (row == null || isEmptyRow(row)) {
                    continue; // 空行（含尾部空行）静默跳过，不算失败
                }
                importRow(row, store, user, userName, result, evaluator);
            }
        }
        return result;
    }

    /** 表头 9 列逐列比对（textOf 已去首尾空白，允许表头带多余空格） */
    static boolean headerMatches(Row head) {
        for (int i = 0; i < HEADERS.length; i++) {
            if (!HEADERS[i].equals(textOf(head, i, null))) {
                return false;
            }
        }
        return true;
    }

    /** 处理单个数据行：先全量校验，任一失败即整行跳过（不部分写入） */
    private void importRow(Row row, EnvironmentStore store, String user, String userName,
                           ImportResult result, FormulaEvaluator evaluator) {
        int excelRow = row.getRowNum() + 1; // Excel 实际行号（1 起）
        List<RowError> errors = new ArrayList<>();

        String name = textOf(row, 0, evaluator);
        String customerType = textOf(row, 1, evaluator);
        String deployVersion = textOf(row, 2, evaluator);
        String productTypeText = textOf(row, 3, evaluator);
        String projectStatus = textOf(row, 4, evaluator);
        String projectManager = textOf(row, 5, evaluator);
        String projectBranch = textOf(row, 6, evaluator);
        String devOwner = textOf(row, 7, evaluator);
        String releasePlanOwner = textOf(row, 8, evaluator);

        // 只有客户名称、其余 8 个字段全空的行：静默跳过（不计成功也不进失败明细）——
        // 模板预填的就是这类「待补录」行，用户没填就直接留着不处理
        if (!isBlank(name) && isBlank(customerType) && isBlank(deployVersion) && isBlank(productTypeText)
                && isBlank(projectStatus) && isBlank(projectManager) && isBlank(projectBranch)
                && isBlank(devOwner) && isBlank(releasePlanOwner)) {
            return;
        }

        // --- 校验：必填缺失 / 枚举不合法（一条行可产出多条字段错误，最后整行跳过） ---
        if (isBlank(name)) {
            errors.add(new RowError(excelRow, "客户名称", "必填项缺失"));
        } else if (INVALID_NAME.matcher(name).find()) {
            errors.add(new RowError(excelRow, "客户名称", "含非法字符（\\ / : * ? \" < > | 与空格不可用）"));
        }
        if (isBlank(customerType)) {
            errors.add(new RowError(excelRow, "客户类型", "必填项缺失"));
        } else if (!CUSTOMER_TYPES.contains(customerType)) {
            errors.add(new RowError(excelRow, "客户类型", "取值不合法，仅支持 " + join(CUSTOMER_TYPES)));
        }
        if (isBlank(deployVersion)) {
            errors.add(new RowError(excelRow, "部署版本", "必填项缺失"));
        }
        if (isBlank(productTypeText)) {
            errors.add(new RowError(excelRow, "产品类型", "必填项缺失（至少填写一个，多个用顿号/逗号分隔）"));
        } else {
            List<String> productTypes = splitMulti(productTypeText);
            if (productTypes.isEmpty()) {
                errors.add(new RowError(excelRow, "产品类型", "必填项缺失（至少填写一个）"));
            } else {
                for (String pt : productTypes) {
                    if (!PRODUCT_TYPES.contains(pt)) {
                        errors.add(new RowError(excelRow, "产品类型",
                                "取值不合法：" + pt + "（仅支持 " + join(PRODUCT_TYPES) + "）"));
                    }
                }
            }
        }
        if (isBlank(projectStatus)) {
            errors.add(new RowError(excelRow, "项目状态", "必填项缺失"));
        } else if (!PROJECT_STATUSES.contains(projectStatus)) {
            errors.add(new RowError(excelRow, "项目状态", "取值不合法，仅支持 " + join(PROJECT_STATUSES)));
        }
        if (isBlank(projectManager)) {
            errors.add(new RowError(excelRow, "项目经理", "必填项缺失"));
        }
        // 项目分支 / 开发负责人 / 发布计划负责人：选填，不做枚举校验

        if (!errors.isEmpty()) {
            result.fail += 1;
            result.errors.addAll(errors);
            return; // 整行跳过，不落库
        }

        // --- 落库：已存在 → 更新非空字段（空白单元格不覆盖已有值）；不存在 → 新建 ---
        // 空白单元格一律跳过不写：新建时字段保持 null 缺省（NON_NULL 序列化不留空串），更新时不覆盖已有值；
        // fieldCount = 实际发生变化的字段数，为 0（数据与库中完全一致）时不写库、不刷新 updatedAt、不记审计
        boolean created = false;
        int fieldCount;
        if (store.exists(name)) {
            Environment existing = store.get(name);
            fieldCount = applyFields(existing, customerType, deployVersion, productTypeText,
                    projectStatus, projectManager, projectBranch, devOwner, releasePlanOwner);
            if (fieldCount > 0) {
                store.update(existing);
            }
        } else {
            Environment fresh = new Environment();
            fresh.setName(name);
            fieldCount = applyFields(fresh, customerType, deployVersion, productTypeText,
                    projectStatus, projectManager, projectBranch, devOwner, releasePlanOwner);
            store.create(fresh);
            created = true;
        }

        // 审计：每个客户一条摘要记录（裁定：不逐字段审计）；无变化的已有客户不记
        if (fieldCount > 0) {
            String auditUser = isBlank(user) ? (isBlank(userName) ? "unknown" : userName) : user;
            auditService.record(auditUser, userName, created ? "新增" : "修改",
                    name, "导入", "导入 " + fieldCount + " 个字段");
        }
        result.success += 1;
    }

    /**
     * 把一行解析出的 8 个字段写入客户对象（新建/更新共用）：
     * 1. 空白单元格一律跳过，字段保持 null 缺省——与全站语义一致
     *    （Environment @JsonInclude NON_NULL、前端 cellValue 判空、审计按缺省省略）；
     * 2. 新值与已有值相同（equals）也跳过——新建时已有值全为 null 不受影响，
     *    更新时同值不写库，使「无变化的更新行」不刷新 updatedAt、不记审计。
     * @return 实际发生变化的字段数，供审计摘要「导入 N 个字段」与无变化判定
     */
    private static int applyFields(Environment env, String customerType, String deployVersion,
                                   String productTypeText, String projectStatus, String projectManager,
                                   String projectBranch, String devOwner, String releasePlanOwner) {
        List<String> productTypes = splitMulti(productTypeText);
        int count = 0;
        if (!isBlank(customerType) && !customerType.equals(env.getCustomerType())) {
            env.setCustomerType(customerType);
            count++;
        }
        if (!isBlank(deployVersion) && !deployVersion.equals(env.getDeployVersion())) {
            env.setDeployVersion(deployVersion);
            count++;
        }
        if (!isBlank(productTypeText) && !productTypes.equals(env.getProductType())) {
            env.setProductType(productTypes);
            count++;
        }
        if (!isBlank(projectStatus) && !projectStatus.equals(env.getProjectStatus())) {
            env.setProjectStatus(projectStatus);
            count++;
        }
        if (!isBlank(projectManager) && !projectManager.equals(env.getProjectManager())) {
            env.setProjectManager(projectManager);
            count++;
        }
        if (!isBlank(projectBranch) && !projectBranch.equals(env.getProjectBranch())) {
            env.setProjectBranch(projectBranch);
            count++;
        }
        if (!isBlank(devOwner) && !devOwner.equals(env.getDevOwner())) {
            env.setDevOwner(devOwner);
            count++;
        }
        if (!isBlank(releasePlanOwner) && !releasePlanOwner.equals(env.getReleasePlanOwner())) {
            env.setReleasePlanOwner(releasePlanOwner);
            count++;
        }
        return count;
    }

    // ===== 工具方法 =====

    /** 读单元格文本：字符串/数字/日期/布尔/公式计算结果统一转文本，去首尾空白。
     *  evaluator 仅在读数据行时传入（公式现算）；表头/空行检测等纯静态场景传 null（无公式需求） */
    private static String textOf(Row row, int colIdx, FormulaEvaluator evaluator) {
        Cell cell = row.getCell(colIdx);
        if (cell == null) {
            return "";
        }
        String text;
        switch (cell.getCellType()) {
            case STRING:
                text = cell.getStringCellValue();
                break;
            case NUMERIC:
                if (DateUtil.isCellDateFormatted(cell)) {
                    // 日期格式单元格按显示值输出（yyyy-MM-dd HH:mm），避免 Excel 日期序列号入库
                    text = new SimpleDateFormat("yyyy-MM-dd HH:mm").format(cell.getDateCellValue());
                } else {
                    // 避免整数被写成 "1.0"：数值为整数时去掉小数部分
                    double num = cell.getNumericCellValue();
                    text = num == Math.floor(num) ? String.valueOf((long) num) : String.valueOf(num);
                }
                break;
            case BOOLEAN:
                text = String.valueOf(cell.getBooleanCellValue());
                break;
            case FORMULA:
                // 公式单元格经 evaluator 现算取值，绝不落 "=SUM(...)" 公式串；
                // 非法公式/求值失败按空文本兜底
                try {
                    text = FORMATTER.formatCellValue(cell, evaluator);
                } catch (RuntimeException e) {
                    text = "";
                }
                break;
            default:
                text = "";
        }
        return text == null ? "" : text.trim();
    }

    /** 整行所有单元格均为空 → 空行（跳过不算失败） */
    private static boolean isEmptyRow(Row row) {
        for (int i = 0; i < HEADERS.length; i++) {
            if (!isBlank(textOf(row, i, null))) {
                return false;
            }
        }
        return true;
    }

    /** 产品类型多值拆分：顿号 / 中英文逗号 / 换行均可作分隔符，去空去重保序 */
    static List<String> splitMulti(String text) {
        List<String> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String part : text.split("[、，,\\n\\r]+")) {
            String v = part.trim();
            if (!v.isEmpty()) {
                seen.add(v);
            }
        }
        out.addAll(seen);
        return out;
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    /** 枚举候选拼接（「a、b、c」形式，报错文案用） */
    private static String join(List<String> values) {
        StringBuilder sb = new StringBuilder();
        for (String v : values) {
            if (sb.length() > 0) {
                sb.append("、");
            }
            sb.append(v);
        }
        return sb.toString();
    }

    // ===== 结果模型（Jackson 序列化为响应 JSON：{success, fail, errors:[{row, field, reason}]}） =====

    /** 单条失败明细：Excel 实际行号 + 字段名 + 中文原因 */
    public static class RowError {
        private final int row;
        private final String field;
        private final String reason;

        public RowError(int row, String field, String reason) {
            this.row = row;
            this.field = field;
            this.reason = reason;
        }

        public int getRow() {
            return row;
        }

        public String getField() {
            return field;
        }

        public String getReason() {
            return reason;
        }
    }

    /** 导入结果：成功条数 / 失败条数 / 失败明细 / 整文件级错误（表头不匹配等，非空时未导入任何行） */
    public static class ImportResult {
        private int success;
        private int fail;
        private String fileError;
        private final List<RowError> errors = new ArrayList<>();

        public int getSuccess() {
            return success;
        }

        public int getFail() {
            return fail;
        }

        public String getFileError() {
            return fileError;
        }

        public void setFileError(String fileError) {
            this.fileError = fileError;
        }

        public List<RowError> getErrors() {
            return errors;
        }
    }
}
