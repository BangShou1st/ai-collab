package com.shitulelv.aicollab.work.domain.policy;

import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;

import java.time.LocalDate;

/** 任务开始日与截止日的领域约束，在审批提案和正式写入前共用。 */
public final class TaskDateRangePolicy {
    private TaskDateRangePolicy() {
    }

    public static void validate(LocalDate startDate, LocalDate dueDate) {
        if (startDate != null && dueDate != null && startDate.isAfter(dueDate)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "startDate 不能晚于 dueDate");
        }
    }
}
