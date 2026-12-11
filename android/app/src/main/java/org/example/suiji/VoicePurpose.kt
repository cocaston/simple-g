package org.example.suiji

private data class VoicePurpose(val labels: Set<String>, val categoryTerms: Set<String>, val objectTerms: Set<String>)

private val petPurpose = VoicePurpose(setOf("宠物"), setOf("宠物", "养宠", "猫粮", "狗粮"),
    setOf("猫粮", "狗粮", "宠物", "绝育", "猫咪", "小狗"))
private val medicalPurpose = VoicePurpose(setOf("医疗"), setOf("医疗", "看病", "医药"),
    setOf("挂号费", "医药费", "药品", "体检", "诊疗费"))
private val healthCoverage = Regex("(?:重疾|重大疾病|医疗|防癌|大病|住院)(?:补充)?(?:保险|险|保障)")
private val coverageNames = setOf("保险", "保单", "保障", "保费")

private val expensePurposes = listOf(
    VoicePurpose(setOf("食物", "食品"), setOf("餐饮", "食材", "生鲜", "食品", "正餐", "蔬果", "外卖"),
        setOf("菜", "蔬菜", "生鲜", "食材", "果蔬", "水果", "鱼", "肉", "米", "番茄", "土豆", "面包", "牛奶", "外卖", "餐费")),
    VoicePurpose(setOf("日用品"), setOf("日用品", "清洁用品", "家居用品"),
        setOf("纸巾", "卫生纸", "洗衣液", "洗洁精", "清洁剂", "纸尿裤")),
    VoicePurpose(setOf("服装"), setOf("服装", "衣物", "鞋帽", "穿搭"), setOf("衣服", "裤子", "鞋", "帽子", "外套")),
    VoicePurpose(setOf("数码", "手机"), setOf("数码", "电子设备", "电脑", "手机"), setOf("电脑", "手机", "耳机", "平板", "键盘")),
    VoicePurpose(setOf("出行"), setOf("出行", "交通", "用车"),
        setOf("电动车", "共享单车", "车费", "车票", "公交", "地铁", "出租车", "网约车", "停车费")),
    VoicePurpose(setOf("住房"), setOf("住房", "居住", "房租", "水电"), setOf("房租", "租金", "物业费", "水费", "电费", "燃气费")),
    VoicePurpose(setOf("娱乐"), setOf("娱乐", "文娱", "游戏"), setOf("电影", "游戏", "演出", "展览")),
    medicalPurpose,
    petPurpose,
    VoicePurpose(setOf("公益"), setOf("公益", "捐赠", "捐款"), setOf("捐款", "捐赠", "善款")),
)

private val incomePurposes = listOf(
    VoicePurpose(setOf("工资"), setOf("工资", "薪资", "薪酬"), setOf("工资", "薪水", "薪资")),
    VoicePurpose(setOf("奖金"), setOf("奖金", "奖励"), setOf("奖金", "年终奖", "绩效奖")),
    VoicePurpose(setOf("兼职"), setOf("兼职", "劳务"), setOf("兼职", "稿费", "劳务费")),
    VoicePurpose(setOf("报销"), setOf("报销"), setOf("报销", "报销款")),
)

private val purchaseVerb = Regex("(?:买|购入|下单|采购|挑)(?:了)?(?:点|些)?")
private val debitForPet = Regex(
    "(?:给|替|为)(?:(?:我家|家里|家中|自家)的?)?(?:宠物[猫狗]?|小?猫(?:咪|猫)?|小?狗(?:狗|子)?)" +
        "(?=买|购入|采购|下单|订|挑|付|看(?:了)?病|(?:做(?:了)?)?体检|(?:打|接种)(?:了)?[\\p{IsHan}]{0,6}疫苗)"
)

internal fun VoiceDraft.canInferParent(categories: List<Category>): Boolean =
    readyToSave && fallbackCategory != null && parent == null && note.isNotBlank() && categories.any {
        it.type == VoiceDraftParser.categoryType(kind) && VoiceDraftParser.isSpecificParent(it.parentName)
    }

internal suspend fun VoiceDraft.withSemanticParent(categories: List<Category>,
    inferPurpose: suspend (String) -> String,
    extractObject: suspend (String) -> String,
): VoiceDraft {
    if (!canInferParent(categories)) return this
    val type = VoiceDraftParser.categoryType(kind)
    val groups = categories.groupsOf(type).filter { VoiceDraftParser.isSpecificParent(it.name) }
    fun matchingGroups(purpose: VoicePurpose) = groups.filter { group ->
        (listOf(group.name) + group.children.map(Category::childName)).any { name ->
            purpose.categoryTerms.any(name::contains)
        }
    }
    if (kind == "expense" && debitForPet.containsMatchIn(note.filterNot(Char::isWhitespace))) {
        val onlyPetGroup = matchingGroups(petPurpose).singleOrNull()
        return onlyPetGroup?.let { withCategoryFallback(categories, it.name) } ?: this
    }
    val purposes = if (type == "income") incomePurposes else expensePurposes
    val label = inferPurpose(note).trim().trimEnd('。', '.', '：', ':')
    val purpose = purposes.singleOrNull { label in it.labels } ?: return this
    val possible = matchingGroups(purpose)
    if (possible.isEmpty()) return this

    val item = extractObject(note).trim().trimEnd('。', '.').trim('「', '」', '“', '”')
    if (item.isEmpty()) return this
    val mentioned = noteMeaning(note)
    val proposed = noteMeaning(item)
    val parts = mentioned.split('，', '。', '、', ';').map(String::trim).filter(String::isNotEmpty)
    val grounded = if (proposed.length == 1) parts.any { it.endsWith(proposed) } else proposed in mentioned
    val resolverTerms = purpose.objectTerms.map(::noteMeaning).toSet()
    val sharedObject = resolverTerms.any { term ->
        if (term.length == 1) proposed.endsWith(term) && parts.any { it.endsWith(term) }
        else term in proposed && term in mentioned
    }
    // Some model answers repeat the broad label rather than the item. Only a single
    // explicit purchase with an identifiable object can verify that answer.
    val explicitPurchase = if (item in purpose.labels) parts.singleOrNull(purchaseVerb::containsMatchIn) else null
    val statedItem = explicitPurchase?.let { part ->
        purchaseVerb.findAll(part).singleOrNull()?.let { part.substring(it.range.last + 1).trim() }
    }
    val broadLabelConfirmed = statedItem != null && resolverTerms.any { term ->
        if (term.length == 1) statedItem == term else statedItem.endsWith(term)
    }
    val healthCoverageConfirmed = purpose == medicalPurpose && "宠物" !in mentioned && healthCoverage.containsMatchIn(mentioned) &&
        (proposed in coverageNames || (grounded && healthCoverage.containsMatchIn(proposed)))
    val verifiedPurpose = sharedObject || broadLabelConfirmed || healthCoverageConfirmed
    if (!grounded && !verifiedPurpose) return this

    val exact = if (grounded) possible.filter { group ->
        noteMeaning(group.name) == proposed || group.children.any { noteMeaning(it.childName) == proposed }
    } else emptyList()
    val parent = if (exact.isNotEmpty()) exact.singleOrNull()?.name
        else if (verifiedPurpose) possible.singleOrNull()?.name else null
    return parent?.let { withCategoryFallback(categories, it) } ?: this
}
