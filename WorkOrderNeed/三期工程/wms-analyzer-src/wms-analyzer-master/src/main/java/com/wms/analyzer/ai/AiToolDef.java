package com.wms.analyzer.ai;

import java.util.Map;

import lombok.Getter;
import lombok.Setter;

/**
 * 暴露给模型的只读工具定义（JSON Schema 形式）。
 */
@Getter
@Setter
public class AiToolDef {

    private String name;
    private String description;
    /** JSON Schema: {"type":"object","properties":{...},"required":[...]}。 */
    private Map<String, Object> parameters;

    public AiToolDef() {
    }

    public AiToolDef(String name, String description, Map<String, Object> parameters) {
        this.name = name;
        this.description = description;
        this.parameters = parameters;
    }
}
