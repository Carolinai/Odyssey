package com.wms.analyzer.web;

import java.util.LinkedHashMap;
import java.util.Map;

import javax.servlet.http.HttpServletRequest;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.wms.analyzer.domain.AppUser;
import com.wms.analyzer.domain.AskMark;
import com.wms.analyzer.domain.AskRecord;
import com.wms.analyzer.domain.ChatMessage;
import com.wms.analyzer.domain.ChatSession;
import com.wms.analyzer.repository.ChatMessageRepository;
import com.wms.analyzer.repository.ChatSessionRepository;
import com.wms.analyzer.service.AskMarkService;
import com.wms.analyzer.util.TextUtil;

/**
 * 「这一次提问解决了没有」的人工标注（见 docs/adr/0010-ask-resolution-mark.md）。
 *
 * <p>这是本平台**唯一一个会写业务状态的接口**（在此之前只写会话 / 附件这类用户自己的东西）。
 * 边界刻意收得很紧：
 * <ul>
 *   <li>只能写"标注值"三个字里的一个，参数里**没有路径、没有文件名、没有仓库** ——
 *       够不到工作副本、镜像仓库与工具结果，只读硬约束（README 第五节）不受影响；</li>
 *   <li>只认**自己问过的**那一次提问（消息所在会话必须是当前账号的），别人的会话压根打不开，
 *       这里再挡一道，免得有人拼消息 id 去改别人的数；</li>
 *   <li>值写进 {@code t_ask_record} 那一行（报表就用它聚合），同时在审计里补一行（类型 {@code ask_mark}）。</li>
 * </ul>
 *
 * <p>路径按"回答消息 id"给：页面上那排按钮挂在回答下面，点的时候手上只有消息 id，
 * 而统计行是在提问收尾时才写的 —— 所以锚点只能是消息（{@link AskRecord#getAnswerMessageId()}）。
 * 方法用 POST：{@code ReadOnlyGuardFilter} 把 PUT / PATCH 一律挡成 405，
 * "改一个已存在的对象"在这个平台上也走 POST。
 */
@RestController
@RequestMapping("/api/asks")
public class AskMarkController {

    private final AskMarkService markService;
    private final ChatMessageRepository messageRepository;
    private final ChatSessionRepository sessionRepository;
    private final SessionSupport sessionSupport;

    public AskMarkController(AskMarkService markService,
                             ChatMessageRepository messageRepository,
                             ChatSessionRepository sessionRepository,
                             SessionSupport sessionSupport) {
        this.markService = markService;
        this.messageRepository = messageRepository;
        this.sessionRepository = sessionRepository;
        this.sessionSupport = sessionSupport;
    }

    /**
     * 标注这一次提问（请求体：{@code {status: "resolved" | "unresolved" | "not_an_issue" | null}}）。
     *
     * <p>{@code status} 缺省或空 = 撤销标注（回到默认值）；传了值但认不出来**明确报错**，
     * 不当作撤销 —— 静默把标注抹掉比报错难查得多。
     *
     * <p>写失败会明确报错（与"统计写入绝不失败"相反）：这是用户按的按钮，
     * 静默丢掉会让整张解决率报表失真。
     */
    @PostMapping("/{messageId}/mark")
    public Map<String, Object> mark(@PathVariable Long messageId,
                                    @RequestBody(required = false) Map<String, Object> body,
                                    HttpServletRequest request) {
        AppUser user = sessionSupport.require(request);
        requireOwnAnswer(messageId, user);
        String raw = WebParams.str(body, "status");
        AskMark mark = AskMark.parse(raw);
        if (mark == null && TextUtil.trimToNull(raw) != null) {
            throw new IllegalArgumentException("不认识的标注值: " + raw);
        }
        AskRecord saved = markService.mark(markService.load(messageId), user, mark);
        Map<String, Object> view = new LinkedHashMap<String, Object>();
        AskMarkService.putMarkFields(view, saved);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("success", Boolean.TRUE);
        out.put("messageId", messageId);
        out.put("mark", view);
        return out;
    }

    /** 这条回答必须属于当前账号自己的会话（标注只归提问人）。 */
    private void requireOwnAnswer(Long messageId, AppUser user) {
        ChatMessage m = messageId == null ? null : messageRepository.findById(messageId).orElse(null);
        if (m == null) {
            throw new IllegalArgumentException("这条回答不存在（可能已被清理）");
        }
        ChatSession session = m.getSessionId() == null ? null
                : sessionRepository.findById(m.getSessionId()).orElse(null);
        if (session == null || user == null || user.getId() == null
                || !user.getId().equals(session.getUserId())) {
            throw new SessionSupport.ForbiddenException("只能给自己问过的提问打标");
        }
    }
}
