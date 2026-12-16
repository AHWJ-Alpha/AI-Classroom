package com.aiclassroom.classroom.prompt

import com.aiclassroom.classroom.domain.ProjectType
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 规划提示词必须告诉模型「这次能写多少」。
 *
 * 只卡 max_tokens 是不够的：模型不知道上限，会一直写到自己满意为止，
 * 然后被服务端截断，JSON 一断整次规划就废了。
 */
class PlannerBudgetTest {

    private val prompt = PlannerPrompt.build("在你家过一个月", ProjectType.SCENE, 4)

    @Test
    fun `规划里写明单元数量与字段长度上限`() {
        assertTrue(prompt.contains("[SIZE_BUDGET]"))
        assertTrue(prompt.contains("单元数量不超过 4 个"), "必须把上限说成具体数字")
        assertTrue(prompt.contains("goal 不超过 40 个字"))
        assertTrue(prompt.contains("chapters 最多 6 条"))
    }

    @Test
    fun `写不完时按优先级取舍而不是截断 JSON`() {
        // 以前这里要求「减少细节」，与 [VALIDATION_RULES] 的「每个单元必须有 goal
        // 和 completionCriteria」直接冲突：模型砍掉 criteria 就整份规划作废，
        // 而分批补细节排在它后面，永远跑不到。现在明确分层。
        assertTrue(prompt.contains("绝不要截断 JSON"))
        assertTrue(prompt.contains("index / title / dependsOn 三个字段必须每个单元都写全"))
        assertTrue(prompt.contains("程序会在之后分批补齐"))
    }

    @Test
    fun `校验规则不再要求模型一次写全 goal 与 completionCriteria`() {
        assertTrue(
            prompt.contains("goal 与 completionCriteria 尽力写；写不全可以留空，程序会补"),
            "必须明确告诉模型这些字段可以留空，否则它会在 token 紧张时砍掉别的",
        )
        assertTrue(prompt.contains("每个单元都必须有 index、title 与 dependsOn"))
    }
}
