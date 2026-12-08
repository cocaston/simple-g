package org.example.suiji

internal suspend fun interpretVoiceDraft(
    draft: VoiceDraft,
    categories: List<Category>,
    possible: List<VoiceParentChoice>,
    complete: suspend (input: String, systemPrompt: String, maxTokens: Int) -> String,
): VoiceDraft {
    val activity = draft.selectActivity(draft.activityFragments(),
        describe = { input -> complete(input,
            "用一个简短中文词组回答。只依据原话。原话没说具体事项就回答未说明。", 24) },
        copyFragment = { input -> complete(input,
            "从原话已有的片段中选择这笔钱对应的具体事情。直接复制片段原文。不能确定就输出未说明。", 24) },
    )
    val selected = if (activity == null) draft else VoiceDraftParser.withVerifiedActivity(draft, activity, categories)
    val choices = if (selected === draft) possible else VoiceDraftParser.parentChoices(selected, categories)
    val matched = selected.withModelParent(categories, choices,
        predict = { input -> complete(input,
            "从已有大类选择事项的用途。只有明确符合大类时才选择它，否则选0。只输出一个编号。", 8) },
        correctSpelling = { note -> complete(note,
            "修正普通话语音转写中的明显错词，不改变原意。原话通顺时保持原样。只输出处理后的原句。",
            (note.length + 8).coerceAtLeast(24)) },
    )
    val income = matched.kind == "income"
    return matched.withSemanticParent(categories,
        inferPurpose = { note -> complete(note,
            if (income) "给简短收入来源分类。类别为工资、奖金、兼职、报销、无法判断。只输出类别。"
            else "给简短消费用途分类。类别为食物、日用品、服装、数码、出行、住房、娱乐、医疗、宠物、公益、无法判断。只输出类别。",
            16) },
        extractObject = { note -> complete(
            if (income) "问题：说「$note」时收到的具体款项是什么？答案："
            else "问题：说「$note」时买的是什么？答案：",
            if (income) "用一个常见中文名词描述原句收到的款项。只回答原句中的词语。"
            else "你是商品编辑。用一个常见中文名词描述原句买的东西。保留它的具体用途。只回答词语。",
            16) },
    )
}
