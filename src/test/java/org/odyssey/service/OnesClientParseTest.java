package org.odyssey.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.odyssey.model.OnesTicket;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OnesClient 解析逻辑单测：样例 JSON 均取自 2026-11-02 实测抓包（工单 #378838、调研文档 §7）。
 */
class OnesClientParseTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void 工单解析_客户字段_产品线_时间换算() throws Exception {
        String json = "{\"data\":{\"buckets\":[{\"tasks\":[{"
                + "\"_AST3JVZw\":{\"uuid\":\"Vfvy75iN\",\"value\":\"赛孚士\"},"
                + "\"assign\":{\"name\":\"游建成\",\"uuid\":\"Xr15YzY5\"},"
                + "\"createTime\":1793615397426704,"
                + "\"deadline\":null,"
                + "\"descriptionText\":\"描述正文\","
                + "\"name\":\"【赛孚士】D2推送到TMS的CR文件预览空白\","
                + "\"number\":378838,"
                + "\"owner\":{\"name\":\"蒲万银\",\"uuid\":\"RbNiGDvm\"},"
                + "\"priority\":{\"value\":\"低\"},"
                + "\"productModules\":[{\"name\":\"培训管理\",\"uuid\":\"SNYNXMJN\"}],"
                + "\"products\":[{\"name\":\"TMS\",\"uuid\":\"NfvccPP53MS6Ceik\"}],"
                + "\"serverUpdateStamp\":1793615404029526,"
                + "\"status\":{\"category\":\"to_do\",\"name\":\"待办\"},"
                + "\"uuid\":\"RbNiGDvmXB8RRW3h\"}]}]}}";

        List<OnesTicket> tickets = OnesClient.parseTickets(mapper.readTree(json));
        assertEquals(1, tickets.size());

        OnesTicket t = tickets.get(0);
        assertEquals("RbNiGDvmXB8RRW3h", t.getUuid());
        assertEquals(378838, t.getNumber());
        assertEquals("赛孚士", t.getCustomerName());
        assertEquals("Vfvy75iN", t.getCustomerUuid());
        assertEquals("游建成", t.getAssignName());
        assertEquals("Xr15YzY5", t.getAssignUuid());
        assertEquals("to_do", t.getStatusCategory());
        assertEquals("TMS", t.getProducts().get(0).getName());
        assertEquals("培训管理", t.getModules().get(0).getName());
        // 微秒 → 毫秒换算
        assertEquals(1793615397426L, t.getCreateTimeMs());
        assertEquals(1793615404029L, t.getServerUpdateStampMs());
        assertNull(t.getDeadline());
    }

    @Test
    void 动态流解析_评论与字段变更分离() throws Exception {
        String json = "["
                + "{\"uuid\":\"xeIZX4us\",\"type\":\"discussion\",\"from\":\"7N3aN44w\","
                + "\"send_time\":1793601294737510,\"text\":\"同步问题，已重新同步\"},"
                + "{\"type\":\"system\",\"subject_id\":\"AxQKZC1B\","
                + "\"send_time\":1793601879091274,\"action\":\"update\",\"object_attr\":\"field\","
                + "\"ext\":{\"field_name\":\"状态\",\"field_uuid\":\"field005\","
                + "\"old_option\":{\"name\":\"待办\",\"uuid\":\"SkzkxJro\"},"
                + "\"new_option\":{\"name\":\"已废弃\",\"uuid\":\"G1PGGxSG\"}}},"
                + "{\"type\":\"system\",\"subject_id\":\"AxQKZC1B\","
                + "\"send_time\":1793601879091275,\"action\":\"update\",\"object_attr\":\"field\","
                + "\"ext\":{\"field_name\":\"负责人\",\"old_value\":\"张三\",\"new_value\":\"李四\"}}"
                + "]";

        org.odyssey.model.OnesTaskMessages msgs =
                OnesClient.parseMessages("taskUuid1", mapper.readTree(json));

        assertEquals(1, msgs.getComments().size());
        assertEquals("同步问题，已重新同步", msgs.getComments().get(0).getText());
        assertEquals("7N3aN44w", msgs.getComments().get(0).getFromUuid());
        assertEquals(1793601294737L, msgs.getComments().get(0).getSendTimeMs());

        assertEquals(2, msgs.getHistories().size());
        // 选项型变更取 option.name
        assertEquals("状态", msgs.getHistories().get(0).getFieldName());
        assertEquals("待办", msgs.getHistories().get(0).getOldValue());
        assertEquals("已废弃", msgs.getHistories().get(0).getNewValue());
        // 非选项型变更回落 old_value/new_value
        assertEquals("张三", msgs.getHistories().get(1).getOldValue());
        assertEquals("李四", msgs.getHistories().get(1).getNewValue());
    }

    @Test
    void 嵌套包装的动态流也能解析() throws Exception {
        String json = "{\"messages\":[{\"uuid\":\"c1\",\"type\":\"discussion\","
                + "\"from\":\"u1\",\"send_time\":1793601294737510,\"text\":\"hi\"}]}";
        org.odyssey.model.OnesTaskMessages msgs =
                OnesClient.parseMessages("t", mapper.readTree(json));
        assertEquals(1, msgs.getComments().size());
    }

    @Test
    void 微秒转毫秒() {
        assertEquals(1793611085494L, OnesClient.microsToMillis(1793611085494130L));
        assertTrue(OnesClient.microsToMillis(0) == 0);
    }

    @Test
    void 附件解析_名称_mime_签名下载地址() throws Exception {
        // 样例取自 2026-11-13 实测 res/attachment/{uuid}?action=download 响应
        String json = "{\"uuid\":\"TCs1eaic\",\"type\":\"file\",\"ref_type\":\"task\","
                + "\"ref_id\":\"9GrtepxRDkgcdDqh\",\"create_time\":1794555674783449,"
                + "\"owner_uuid\":\"9GrtepxR\",\"status\":1,"
                + "\"name\":\"lQLPJwiMF6lNvYnNApHNBaywVVjTOCUwNaUKxpCSQx6VAA_1452_657.png\","
                + "\"hash\":\"FonpRGgObkoBdZkITILeJv9cmLq3\",\"mime\":\"image/png\","
                + "\"size\":120513,\"image_width\":1452,\"image_height\":657,"
                + "\"url\":\"http://10.10.191.213/api/project/file/attachment/FonpRGgObkoBdZkITILeJv9cmLq3"
                + "?e=1794559712&action=download&filename=x.png&token=VXu2kld82Q4:LMhWfn4Fgs8\"}";

        OnesClient.OnesAttachment a = OnesClient.parseAttachment(mapper.readTree(json));

        assertEquals("TCs1eaic", a.getUuid());
        assertEquals("lQLPJwiMF6lNvYnNApHNBaywVVjTOCUwNaUKxpCSQx6VAA_1452_657.png", a.getName());
        assertEquals("image/png", a.getMime());
        assertEquals(120513, a.getSize());
        assertTrue(a.getUrl().contains("token="), "签名下载地址必须包含 token 参数");
    }

    @Test
    void 附件mime转扩展名() {
        assertEquals(".png", OnesClient.OnesAttachment.extOf("image/png"));
        assertEquals(".jpg", OnesClient.OnesAttachment.extOf("image/jpeg"));
        assertEquals(".gif", OnesClient.OnesAttachment.extOf("image/gif"));
        assertEquals(".bin", OnesClient.OnesAttachment.extOf("application/octet-stream"));
        assertEquals(".bin", OnesClient.OnesAttachment.extOf(null));
    }

    @Test
    void 工单附件列表解析() throws Exception {
        // 样例取自 2026-11-16 实测 GraphQL（uuid_in 过滤单工单 + attachments 子字段，工单 #380933）
        String json = "{\"data\":{\"buckets\":[{\"tasks\":[{"
                + "\"uuid\":\"NrHb1FjEqV9lFa4N\",\"number\":380933,"
                + "\"attachments\":[{\"name\":\"image.png\",\"size\":588714,\"uuid\":\"GfhA2uJQ\"},"
                + "{\"name\":\"image.png\",\"size\":588212,\"uuid\":\"AGkBJgj9\"}]}]}]}}";

        List<OnesClient.OnesAttachment> atts =
                OnesClient.parseTaskAttachments(mapper.readTree(json));

        assertEquals(2, atts.size());
        assertEquals("GfhA2uJQ", atts.get(0).getUuid());
        assertEquals("image.png", atts.get(0).getName());
        assertEquals(588714, atts.get(0).getSize());
    }

    @Test
    void 工单附件列表_空响应() throws Exception {
        String json = "{\"data\":{\"buckets\":[{\"tasks\":[]}]}}";
        assertTrue(OnesClient.parseTaskAttachments(mapper.readTree(json)).isEmpty());
    }

    @Test
    void 工单附件列表_tasks直查结构解析() throws Exception {
        // buckets+filterGroup 查询在 ONES 服务端不稳定（时好时 500/返回空），改用 tasks 直查；
        // 样例取自 2026-11-16 实测（工单 #380809，直查返回 2 张截图）
        String json = "{\"data\":{\"tasks\":[{"
                + "\"uuid\":\"2AxKvFyec2WF1cAe\",\"name\":\"打印时提示预配失败\","
                + "\"attachments\":[{\"name\":\"image.png\",\"size\":345808,\"uuid\":\"6ez5v4SQ\"},"
                + "{\"name\":\"image.png\",\"size\":326287,\"uuid\":\"7MNtifaA\"}]}]}}";

        List<OnesClient.OnesAttachment> atts =
                OnesClient.parseTaskAttachments(mapper.readTree(json));

        assertEquals(2, atts.size());
        assertEquals("6ez5v4SQ", atts.get(0).getUuid());
        assertEquals("image.png", atts.get(0).getName());
        assertEquals(345808, atts.get(0).getSize());
    }

    @Test
    void 工单附件批量解析_按工单uuid分组() throws Exception {
        // 报告截图分析用批量查询（一次 uuid_in 多工单），返回按工单分组的附件
        String json = "{\"data\":{\"tasks\":["
                + "{\"uuid\":\"taskA\",\"attachments\":[{\"name\":\"a.png\",\"size\":1,\"uuid\":\"x1\"}]},"
                + "{\"uuid\":\"taskB\",\"attachments\":[]},"
                + "{\"uuid\":\"taskC\",\"attachments\":[{\"name\":\"b.png\",\"size\":2,\"uuid\":\"y1\"},"
                + "{\"name\":\"c.png\",\"size\":3,\"uuid\":\"y2\"}]}]}}";

        Map<String, List<OnesClient.OnesAttachment>> grouped =
                OnesClient.parseTaskAttachmentsGrouped(mapper.readTree(json));

        assertEquals(1, grouped.get("taskA").size());
        assertEquals("x1", grouped.get("taskA").get(0).getUuid());
        assertEquals(0, grouped.get("taskB").size());
        assertEquals(2, grouped.get("taskC").size());
        assertEquals("y2", grouped.get("taskC").get(1).getUuid());
    }
}
