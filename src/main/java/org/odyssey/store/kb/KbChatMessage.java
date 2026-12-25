package org.odyssey.store.kb;

import java.util.ArrayList;
import java.util.List;

/**
 * 知识库问答消息值对象（B2 Task 11）：对应 {@link KbMessageStore}#append 的一条消息。
 *
 * <p>与 kb_message 表行对应（不含 message_id/created_at——两者由 Store 落库时生成）。
 * citations 为引用出处集合（元素结构由调用方/接口层约定，Store 只做 JSON 透传），
 * images 暂存空集合（图片问答 B5 启用）。
 */
public class KbChatMessage {

    /** 消息角色：用户提问 */
    public static final String ROLE_USER = "user";
    /** 消息角色：助手回答 */
    public static final String ROLE_ASSISTANT = "assistant";

    /** user / assistant */
    private String role;
    /** 消息正文 */
    private String content;
    /** 引用出处集合（assistant 消息用，可空） */
    private List<Object> citations = new ArrayList<>();
    /** 图片集合（B5 前恒为空集合） */
    private List<Object> images = new ArrayList<>();

    public KbChatMessage() {
    }

    public KbChatMessage(String role, String content) {
        this.role = role;
        this.content = content;
    }

    public KbChatMessage(String role, String content, List<Object> citations) {
        this.role = role;
        this.content = content;
        this.citations = citations == null ? new ArrayList<>() : citations;
    }

    public String getRole() {
        return role;
    }

    public void setRole(String role) {
        this.role = role;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public List<Object> getCitations() {
        return citations;
    }

    public void setCitations(List<Object> citations) {
        this.citations = citations == null ? new ArrayList<>() : citations;
    }

    public List<Object> getImages() {
        return images;
    }

    public void setImages(List<Object> images) {
        this.images = images == null ? new ArrayList<>() : images;
    }
}
