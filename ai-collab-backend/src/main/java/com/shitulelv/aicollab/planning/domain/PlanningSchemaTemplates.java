package com.shitulelv.aicollab.planning.domain;

import java.util.List;

/**
 * 规划结构化输出的 schema 模板（骨架 / 细节）。
 *
 * <p>P5 起规划生成整体迁到 Python，Java 不再保留进程内生成 / 修复 / 反思，
 * 但<b>结构化契约必须留在 Java 单一来源</b>：能力探针（{@code AiCapabilityProbeService}）
 * 与规划结果回调（{@code PlanningAttemptResultService}）都要用同一份 schema 判定
 * 模型输出是否合规。schema 放这里而不是放在调用方，是为了让"探针通过"
 * 继续等价于"真实规划该模型可用"。</p>
 */
public final class PlanningSchemaTemplates {

    // 骨架 schema：只含身份字段——没有 assigneeId、没有细节字段、没有来源；
    // targetDate 可空但必须出现在输出里。
    private static final String SKELETON_SCHEMA_TEMPLATE = """
            {"type":"object","required":["summary","assumptions","risks","milestones","tasks"],
            "properties":{"summary":{"type":"string","minLength":1,"maxLength":300},
            "assumptions":{"type":"array","items":{"type":"string","maxLength":160},"maxItems":8},
            "risks":{"type":"array","items":{"type":"string","maxLength":160},"maxItems":8},"milestones":{"type":"array","items":{"type":"object",
            "required":["tempKey","title","objective","targetDate","sortOrder"],
            "properties":{"tempKey":{"type":"string","minLength":1,"maxLength":40},"title":{"type":"string","minLength":1,"maxLength":80},"objective":{"type":"string","minLength":1,"maxLength":180},
            "targetDate":{"type":["string","null"],"format":"date"},"sortOrder":{"type":"integer","minimum":0}},
            "additionalProperties":false},"minItems":{{MIN_MILESTONES}},"maxItems":{{MAX_MILESTONES}}},
            "tasks":{"type":"array","items":{"type":"object",
            "required":["tempKey","milestoneTempKey","title","objective","sortOrder"],
            "properties":{"tempKey":{"type":"string","minLength":1,"maxLength":40},"milestoneTempKey":{"type":"string","minLength":1,"maxLength":40},"title":{"type":"string","minLength":1,"maxLength":80},
            "objective":{"type":"string","minLength":1,"maxLength":180},"sortOrder":{"type":"integer","minimum":0}},
            "additionalProperties":false},"minItems":{{MIN_TASKS}},"maxItems":{{MAX_TASKS}}}
            },
            "additionalProperties":false}
            """;

    // 细节 schema：按 tempKey 补齐的业务字段——所有业务字段必填；
    // 可空字段（estimatedHours / startDate / dueDate / suggestedAssigneeId）必须显式出现。
    private static final String DETAIL_SCHEMA_TEMPLATE = """
            {"type":"object","required":["milestones","tasks"],
            "properties":{"milestones":{"type":"array","minItems":{{MILESTONE_COUNT}},"maxItems":{{MILESTONE_COUNT}},"items":{"type":"object",
            "required":["tempKey","description","sourceRefs"],
            "properties":{"tempKey":{"type":"string","minLength":1},"description":{"type":"string","minLength":1,"maxLength":400},
            "sourceRefs":{"type":"array","maxItems":{{SOURCE_REF_LIMIT}},"items":{"type":"string"}}},
            "additionalProperties":false}},
            "tasks":{"type":"array","minItems":{{TASK_COUNT}},"maxItems":{{TASK_COUNT}},"items":{"type":"object",
            "required":["tempKey","description","priority","estimatedHours","startDate","dueDate",
              "suggestedAssigneeId","dependencyTempKeys","sourceRefs"],
            "properties":{"tempKey":{"type":"string","minLength":1},"description":{"type":"string","minLength":1,"maxLength":400},
            "priority":{"type":"string","enum":["LOW","MEDIUM","HIGH","URGENT"]},
            "estimatedHours":{"type":["number","null"]},
            "startDate":{"type":["string","null"],"format":"date"},
            "dueDate":{"type":["string","null"],"format":"date"},
            "suggestedAssigneeId":{"type":["string","null"],"format":"uuid"},
            "dependencyTempKeys":{"type":"array","maxItems":{{DEPENDENCY_LIMIT}},"items":{"type":"string"}},
            "sourceRefs":{"type":"array","maxItems":{{SOURCE_REF_LIMIT}},"items":{"type":"string"}}},
            "additionalProperties":false}}},
            "additionalProperties":false}
            """;

    private PlanningSchemaTemplates() {
    }

    /** 骨架阶段 schema。 */
    public static String skeletonSchema(int maxTaskCount) {
        if (maxTaskCount < 1 || maxTaskCount > 40) {
            throw new IllegalArgumentException("maxTaskCount must be between 1 and 40");
        }
        return SKELETON_SCHEMA_TEMPLATE
                .replace("{{MIN_MILESTONES}}", "1")
                .replace("{{MAX_MILESTONES}}", Integer.toString(Math.min(8, maxTaskCount)))
                .replace("{{MIN_TASKS}}", "1")
                .replace("{{MAX_TASKS}}", Integer.toString(maxTaskCount));
    }

    /** 细节阶段 schema；{@code availableSources} 为骨架已核验来源数。 */
    public static String detailSchema(TaskPlanDraft skeleton,
                                      List<PlanMilestone> milestones,
                                      List<PlanTask> tasks,
                                      int availableSources) {
        int sourceRefLimit = Math.min(5, Math.max(0, availableSources));
        return DETAIL_SCHEMA_TEMPLATE
                .replace("{{MILESTONE_COUNT}}", Integer.toString(milestones.size()))
                .replace("{{TASK_COUNT}}", Integer.toString(tasks.size()))
                .replace("{{SOURCE_REF_LIMIT}}", Integer.toString(sourceRefLimit))
                .replace("{{DEPENDENCY_LIMIT}}", Integer.toString(Math.max(0, skeleton.tasks().size() - 1)));
    }

    /** 细节阶段 schema；来源上限按骨架自带来源数推导。 */
    public static String detailSchema(TaskPlanDraft skeleton,
                                      List<PlanMilestone> milestones,
                                      List<PlanTask> tasks) {
        return detailSchema(skeleton, milestones, tasks, skeleton.sources().size());
    }

    /** 细节阶段 schema；里程碑与任务取骨架自带集合。 */
    public static String detailSchema(TaskPlanDraft skeleton) {
        return detailSchema(skeleton, skeleton.milestones(), skeleton.tasks());
    }
}
