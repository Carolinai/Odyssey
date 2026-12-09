package com.wms.analyzer.web.dto;

import java.util.LinkedHashMap;
import java.util.Map;

import lombok.Getter;
import lombok.Setter;

/**
 * 提问请求。
 */
@Getter
@Setter
public class AskRequest {

    /** 会话标识，为空表示新建一个会话。 */
    private String sessionKey;

    /** 问题文字描述。 */
    private String question;

    /** 三端各自选中的分支：{"backend":"master","pc":"dev","pda":"release/1.0"}。 */
    private Map<String, String> branches = new LinkedHashMap<String, String>();

    /** 使用哪个模型配置。 */
    private Long modelConfigId;

    /** 思考级别：OFF / LOW / MEDIUM / HIGH / AUTO。 */
    private String thinkingLevel;

    /**
     * 第几次续查：0 或缺省 = 首次提问。
     *
     * <p>前端点「继续查」时自增后回传。服务端按它叠加预算，并把它**夹到**
     * {@code app.ai.max-continues} 以内 —— 客户端给的数字不可信，能加多少预算由配置说了算。
     */
    private int resumeCount;
}
