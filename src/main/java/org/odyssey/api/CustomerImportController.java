package org.odyssey.api;

import org.odyssey.service.AuthService;
import org.odyssey.service.CustomerImportService;
import org.odyssey.store.EnvironmentStore;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import javax.servlet.http.HttpServletRequest;

/**
 * 客户列表数据导入接口（四期工程新增字段批量导入）：
 * GET  /api/environments/import-template → 下载 .xlsx 模板（首列预填未填写四期字段的客户）
 * POST /api/environments/import          → 上传 .xlsx 导入，返回 {success, fail, errors}
 */
@RestController
@RequestMapping("/api/environments")
public class CustomerImportController {

    private static final MediaType XLSX =
            MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");

    private final EnvironmentStore store;

    private final CustomerImportService importService;

    private final AuthService authService;

    public CustomerImportController(EnvironmentStore store, CustomerImportService importService,
                                    AuthService authService) {
        this.store = store;
        this.importService = importService;
        this.authService = authService;
    }

    /** 下载导入模板：必填列表头红字，第一列预填未填写过四期字段的客户名称（按更新时间倒序） */
    @GetMapping("/import-template")
    public ResponseEntity<byte[]> template() throws IOException {
        byte[] body = importService.buildTemplate(store.list());
        HttpHeaders headers = new HttpHeaders();
        headers.setContentDisposition(ContentDisposition.attachment()
                .filename("客户导入模板.xlsx", StandardCharsets.UTF_8)
                .build());
        headers.setContentType(XLSX);
        return ResponseEntity.ok().headers(headers).body(body);
    }

    /** 单个导入文件体积上限 10MB：XSSF 解析会把 zip 展开成整载 XML DOM，膨胀系数大，
     *  无上限可被构造文件打爆生产 JVM（与 ImageController「图片不能超过 10MB」同口径） */
    private static final long MAX_IMPORT_BYTES = 10L * 1024 * 1024;

    /** 上传 .xlsx 导入：逐行校验，已存在客户更新、不存在新建，失败行整行跳过并逐条报错 */
    @PostMapping("/import")
    public CustomerImportService.ImportResult importFile(
            @RequestParam("file") MultipartFile file, HttpServletRequest request) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("上传文件为空");
        }
        if (file.getSize() > MAX_IMPORT_BYTES) {
            throw new IllegalArgumentException("文件过大，Excel 导入限 10MB 以内");
        }
        // xlsx = ZIP 容器（魔数 PK\x03\x04）：拦截改名 .xls（OLE2 头）/其他格式，避免 POI 解析异常走 500
        try (InputStream head = file.getInputStream()) {
            byte[] magic = new byte[4];
            if (head.read(magic) != 4 || magic[0] != 'P' || magic[1] != 'K'
                    || magic[2] != 0x03 || magic[3] != 0x04) {
                throw new IllegalArgumentException("文件格式不正确，仅支持 .xlsx");
            }
        }
        try {
            return importService.importWorkbook(file.getInputStream(), store,
                    authService.currentUser(request), authService.currentUserName(request));
        } catch (IOException e) {
            // 魔数通过但内容损坏/非 xlsx 结构：按用户输入错误处理（400），避免 500
            throw new IllegalArgumentException("文件格式不正确，仅支持 .xlsx");
        }
    }
}
