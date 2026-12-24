package org.odyssey.service.kb;

import java.util.Collections;
import java.util.List;

/**
 * 统一文档提取结果：若干带定位信息的文本块，顺序即文档阅读顺序。
 */
public class ExtractResult {

    /** 提取出的文本块列表（不会为 null；空文档可能是空列表） */
    private final List<ExtractedBlock> blocks;

    public ExtractResult(List<ExtractedBlock> blocks) {
        this.blocks = Collections.unmodifiableList(blocks);
    }

    public List<ExtractedBlock> getBlocks() {
        return blocks;
    }
}
