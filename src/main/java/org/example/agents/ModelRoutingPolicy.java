package org.example.agents;

import java.util.Map;

public final class ModelRoutingPolicy {
    private final String planningModel;
    private final String executionModel;

    public ModelRoutingPolicy(String planningModel, String executionModel) {
        this.planningModel = planningModel;
        this.executionModel = executionModel;
    }

    public static ModelRoutingPolicy fromEnvironment(String defaultModel) {
        Map<String, String> env = System.getenv();
        String planning = env.getOrDefault("LLM_PLANNING_MODEL", defaultModel);
        String execution = env.getOrDefault("LLM_EXECUTION_MODEL", defaultModel);
        return new ModelRoutingPolicy(planning, execution);
    }

    public String modelForNode(String nodeKey, int planVersion) {
        if ("REQUIREMENTS".equals(nodeKey) || "ARCHITECT".equals(nodeKey) || planVersion > 1) {
            return planningModel;
        }
        return executionModel;
    }
}
