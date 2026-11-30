package com.shitulelv.aicollab.planning.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 规划结构化输出的 schema 契约（P7：schema 单一来源从 Java 编排器迁到
 * {@link PlanningSchemaTemplates}，Python 生成与能力探针共用同一份）。
 */
class PlanningSchemaTemplatesTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void schemaBoundsTasksAndMilestonesToTheRequestedPlanSize() throws Exception {
        JsonNode schema = json.readTree(PlanningSchemaTemplates.skeletonSchema(4));

        assertThat(schema.at("/properties/tasks/maxItems").intValue()).isEqualTo(4);
        assertThat(schema.at("/properties/milestones/maxItems").intValue()).isEqualTo(4);
        assertThat(schema.at("/properties/assumptions/maxItems").intValue()).isEqualTo(8);
        assertThat(schema.at("/properties/risks/items/maxLength").intValue()).isEqualTo(160);
        assertThat(schema.at("/properties/summary/maxLength").intValue()).isEqualTo(300);
        assertThat(schema.at("/properties/tasks/items/properties/title/maxLength").intValue()).isEqualTo(80);
        assertThat(schema.at("/properties/tasks/items/properties/objective/maxLength").intValue()).isEqualTo(180);
    }

    @Test
    void schemaPreservesTheProductMaximumForLargerPlans() throws Exception {
        JsonNode schema = json.readTree(PlanningSchemaTemplates.skeletonSchema(40));

        assertThat(schema.at("/properties/tasks/maxItems").intValue()).isEqualTo(40);
        assertThat(schema.at("/properties/milestones/maxItems").intValue()).isEqualTo(8);
    }

    @Test
    void schemaRejectsTaskLimitsOutsideTheCreatePlanContract() {
        assertThatThrownBy(() -> PlanningSchemaTemplates.skeletonSchema(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PlanningSchemaTemplates.skeletonSchema(41))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void detailSchemaBoundsOutputToTheSkeletonAndAvailableSources() throws Exception {
        List<PlanMilestone> milestones = List.of(
                new PlanMilestone("m1", "里程碑 1", "目标", null, null, 0, List.of()),
                new PlanMilestone("m2", "里程碑 2", "目标", null, null, 1, List.of()));
        List<PlanTask> tasks = List.of(
                new PlanTask("t1", "m1", "任务 1", "目标", null, null, null, null, null,
                        null, null, List.of(), List.of(), 0),
                new PlanTask("t2", "m1", "任务 2", "目标", null, null, null, null, null,
                        null, null, List.of(), List.of(), 1),
                new PlanTask("t3", "m2", "任务 3", "目标", null, null, null, null, null,
                        null, null, List.of(), List.of(), 2),
                new PlanTask("t4", "m2", "任务 4", "目标", null, null, null, null, null,
                        null, null, List.of(), List.of(), 3));
        TaskPlanDraft skeleton = new TaskPlanDraft("摘要", List.of(), List.of(), milestones, tasks,
                List.of(new PlanSource("S1", null, "文档 1", "依据"),
                        new PlanSource("S2", null, "文档 2", "依据")));

        JsonNode schema = json.readTree(PlanningSchemaTemplates.detailSchema(skeleton));

        assertThat(schema.at("/properties/milestones/minItems").intValue()).isEqualTo(2);
        assertThat(schema.at("/properties/milestones/maxItems").intValue()).isEqualTo(2);
        assertThat(schema.at("/properties/tasks/minItems").intValue()).isEqualTo(4);
        assertThat(schema.at("/properties/tasks/maxItems").intValue()).isEqualTo(4);
        assertThat(schema.at("/properties/tasks/items/properties/description/maxLength").intValue()).isEqualTo(400);
        assertThat(schema.at("/properties/tasks/items/properties/sourceRefs/maxItems").intValue()).isEqualTo(2);
        assertThat(schema.at("/properties/tasks/items/properties/dependencyTempKeys/maxItems").intValue()).isEqualTo(3);
        assertThat(PlanningSchemaTemplates.detailSchema(skeleton)).doesNotContain("{{");

        JsonNode firstBatch = json.readTree(PlanningSchemaTemplates.detailSchema(
                skeleton, milestones.subList(0, 1), tasks.subList(0, 2)));
        assertThat(firstBatch.at("/properties/milestones/minItems").intValue()).isEqualTo(1);
        assertThat(firstBatch.at("/properties/milestones/maxItems").intValue()).isEqualTo(1);
        assertThat(firstBatch.at("/properties/tasks/minItems").intValue()).isEqualTo(2);
        assertThat(firstBatch.at("/properties/tasks/maxItems").intValue()).isEqualTo(2);
    }

    @Test
    void detailSchemaSupportsTheProductTaskCeiling() throws Exception {
        TaskPlanDraft skeleton = new TaskPlanDraft("摘要", List.of(), List.of(),
                Collections.nCopies(8, null),
                Collections.nCopies(40, null), List.of());

        JsonNode schema = json.readTree(PlanningSchemaTemplates.detailSchema(skeleton));

        assertThat(schema.at("/properties/milestones/maxItems").intValue()).isEqualTo(8);
        assertThat(schema.at("/properties/tasks/minItems").intValue()).isEqualTo(40);
        assertThat(schema.at("/properties/tasks/maxItems").intValue()).isEqualTo(40);
        assertThat(schema.at("/properties/tasks/items/properties/sourceRefs/maxItems").intValue()).isZero();
        assertThat(schema.at("/properties/tasks/items/properties/dependencyTempKeys/maxItems").intValue()).isEqualTo(39);
    }
}