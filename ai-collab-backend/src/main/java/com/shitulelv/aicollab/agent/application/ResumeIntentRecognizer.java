package com.shitulelv.aicollab.agent.application;

/**
 * 暂停运行下用户输入的续跑意图识别（纯函数，无模型请求、无关键词库平台）。
 *
 * <p>三值判定：</p>
 * <ul>
 *   <li>{@code RESUME}：输入整体就是一句明确的续跑表达（"继续""请继续""继续吧"
 *       "接着做""恢复执行""继续刚才的任务""把剩下的做完"等），可分流到 resume 用例；</li>
 *   <li>{@code AMBIGUOUS}：含有"继续/接着/恢复"等字样但带新要求、询问或否定语境
 *       （"继续刚才的任务，把风险也看一下""如何继续""继续检查另一个项目"），
 *       不能直接续跑，需要澄清；</li>
 *   <li>{@code UNRELATED}：与续跑无关的普通内容（含"不继续了"等否定表达）。</li>
 * </ul>
 *
 * <p>识别只是"是否为一句完整续跑话"的保守判断：只有整句匹配续跑短语才算 RESUME，
 * 看到子串一律不算，避免把新目标误当控制操作。</p>
 */
public final class ResumeIntentRecognizer {

    public enum Intent { RESUME, RESUME_WITH_INSTRUCTION, AMBIGUOUS, UNRELATED }

    private ResumeIntentRecognizer() {
    }

    /** 续跑动词：句首出现这些词才可能构成续跑表达。 */
    private static final String RESUME_VERBS = "继续|接着|恢复";

    /** 动词后允许出现的修饰/语气字符集：覆盖"吧/执行/做/任务/刚才的/剩下的"等组合，
     *  出现集合之外的实词（"检查""生成""另一个"）即视为带新要求。 */
    private static final String RESUME_TAIL_CHARS = "执行做干吧呀啊哦哈呗啦了嘞任务工作事情先头前刚才之那的剩下余未完成";

    /** 同一暂停目标内的聚焦补充词；仅在整句明确以续跑收尾或以续跑开头时接受。 */
    private static final String REFINEMENT_MARKERS = "(?:重点(?:补充|补上|补齐)?|补上|补充|补齐|完善|聚焦|优先|着重)";
    private static final String NEW_SCOPE_MARKERS = "(?:另一个|其他项目|新项目|新任务|新目标|新的任务|新建|重新开始|另外创建|切换到)";
    private static final java.util.regex.Pattern REFINEMENT_THEN_RESUME = java.util.regex.Pattern
            .compile("(?s)^" + REFINEMENT_MARKERS + ".{1,300}[，,、；;\\s]*(?:" + RESUME_VERBS
                    + ")[" + RESUME_TAIL_CHARS + "]*$");
    private static final java.util.regex.Pattern RESUME_THEN_REFINEMENT = java.util.regex.Pattern
            .compile("(?s)^(?:" + RESUME_VERBS + ")[" + RESUME_TAIL_CHARS + "]*[，,、；;\\s]+"
                    + REFINEMENT_MARKERS + ".{1,300}$");

    /** 前置礼貌/过渡语：匹配前剥离（"好的，继续""可以的话继续吧"）。 */
    private static final java.util.regex.Pattern POLITE_PREFIX = java.util.regex.Pattern
            .compile("^(好了|好的|行|可以|那|麻烦|辛苦|劳烦|请|帮忙|帮我|给我)+(的话)?[，,。.\\s]*");

    /** 恢复类特殊句式：动词集合表达不了的"把剩下的做完"。 */
    private static final java.util.regex.Pattern FINISH_REST = java.util.regex.Pattern
            .compile("^把(剩下|剩余|未完成)的(任务|工作|事情)?(全部)?(做完|完成|干完|做完吧)$"
                    + "|^(做完|干完|完成)(剩下|剩余)的(任务|工作|事情)?(吧)?$");

    public static Intent classify(String input) {
        if (input == null) return Intent.UNRELATED;
        String normalized = input.replaceAll("\\s+", "").replaceAll("^[。．,!！?？~、;；:：]+|[。．,!！?？~、;；:：]+$", "");
        if (normalized.isEmpty()) return Intent.UNRELATED;
        String candidate = POLITE_PREFIX.matcher(normalized).replaceFirst("");
        if (candidate.isEmpty()) return Intent.UNRELATED;
        if (FINISH_REST.matcher(candidate).matches()) return Intent.RESUME;
        // 否定语境：明确不继续，属于普通内容（暂停态下走引导，不恢复）
        if (candidate.matches("^(先|暂)?不(要|再|用|必|需|须)?(继续|接着|恢复).*$")
                || candidate.contains("不继续") || candidate.contains("不再继续")
                || candidate.contains("不要继续") || candidate.contains("不用继续")
                || candidate.contains("先不继续") || candidate.contains("暂不继续")
                || candidate.contains("无需继续") || candidate.contains("无须继续")
                || candidate.contains("别继续")) {
            return Intent.UNRELATED;
        }
        if (!candidate.matches("(?s)^.*(" + RESUME_VERBS + ").*$")) return Intent.UNRELATED;
        // 疑问/询问语气：不是控制操作（"如何继续""可以继续吗"）
        if (candidate.contains("是否") || candidate.contains("吗") || candidate.contains("呢")
                || candidate.contains("能不能") || candidate.contains("可不可以") || candidate.contains("要不要")
                || candidate.contains("怎么") || candidate.contains("如何") || candidate.contains("怎样")
                || candidate.contains("?") || candidate.contains("？")) {
            return Intent.AMBIGUOUS;
        }
        // 仅允许明确表达“同一目标内聚焦/补充”且仍明确请求续跑的窄句式。
        // 带新项目/新任务意图仍按普通歧义输入拦截，不改写暂停运行目标。
        if (!candidate.matches("(?s).*" + NEW_SCOPE_MARKERS + ".*")
                && (REFINEMENT_THEN_RESUME.matcher(candidate).matches()
                    || RESUME_THEN_REFINEMENT.matcher(candidate).matches())) {
            return Intent.RESUME_WITH_INSTRUCTION;
        }
        // 整句必须由动词 + 允许的修饰字符组成：带新要求（"继续，把截止日期改成周五"）则澄清
        if (candidate.matches("^(" + RESUME_VERBS + ")[" + RESUME_TAIL_CHARS + "]*$")) {
            return Intent.RESUME;
        }
        return Intent.AMBIGUOUS;
    }
}
