package org.example.suiji

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.util.Locale

internal val kinds = linkedMapOf("expense" to "支出", "income" to "收入", "refund" to "退款", "transfer" to "转账")
internal fun json(vararg values: Pair<String, Any>): JSONObject = JSONObject().apply { values.forEach { put(it.first, it.second) } }
internal fun JSONArray.objects() = List(length()) { getJSONObject(it) }
internal fun JSONObject.array(name: String) = optJSONArray(name) ?: JSONArray()

internal fun parseAmount(value: String): Long {
    val clean = value.trim().replace('。', '.').replace('．', '.')
    require(Regex("(?:[0-9]+(?:\\.[0-9]{0,2})?|\\.[0-9]{1,2})").matches(clean)) { "请输入有效金额，最多两位小数" }
    val cents = BigDecimal(clean).movePointRight(2)
    require(cents in BigDecimal.ONE..BigDecimal.valueOf(999_999_999_999)) { "金额必须大于 0，且不超过 9,999,999,999.99 元" }
    return cents.longValueExact()
}

internal fun amountText(value: Long) = BigDecimal.valueOf(value, 2).toPlainString()
internal fun money(value: BigInteger): String = NumberFormat.getNumberInstance(Locale.CHINA).apply {
    minimumFractionDigits = 2
    maximumFractionDigits = 2
}.format(BigDecimal(value, 2))
internal fun money(value: Long) = money(BigInteger.valueOf(value))
internal fun JSONObject.exact(name: String) = optString(name, "0").toBigInteger()

internal data class Category(val id: String, val name: String, val type: String, val version: Int,
    val icon: String = "", val parentIcon: String = "",
) {
    val parentName get() = name.substringBefore('/').trim()
    val childName get() = name.substringAfter('/', "").trim()

    companion object {
        fun read(data: JSONObject) = Category(data.getString("id"), data.getString("name"), data.getString("type"), data.getInt("version"))
    }
}

internal data class CategoryGroup(val name: String, val direct: Category?, val children: List<Category>) {
    val type get() = direct?.type ?: children.first().type
    val iconChoice get() = direct?.icon?.takeIf(String::isNotBlank) ?: (direct ?: children.first()).parentIcon
    val defaultIcon get() = (direct ?: children.first()).let { categoryIcon(it.copy(icon = ""), type) }
    val icon get() = categoryIconLibrary.keys.find { it.name == iconChoice } ?: defaultIcon
}

internal fun List<Category>.groupsOf(type: String): List<CategoryGroup> = filter { it.type == type }
    .groupBy { it.parentName.ifEmpty { it.name } }
    .map { (name, items) ->
        CategoryGroup(name, items.firstOrNull { it.childName.isBlank() }, items.filter { it.childName.isNotBlank() })
    }

internal data class Entry(
    val id: String,
    val date: LocalDate,
    val kind: String,
    val cents: Long,
    val category: String,
    val note: String,
    val version: Int = 0,
    val createdAt: Instant? = null,
) {
    fun body() = json("id" to id, "date" to date.toString(), "kind" to kind, "cents" to cents, "category" to category, "note" to note)

    fun timeOnDate(zone: ZoneId): LocalTime? = createdAt?.atZone(zone)?.takeIf { it.toLocalDate() == date }?.toLocalTime()

    companion object {
        fun read(data: JSONObject) = Entry(
            data.getString("id"), LocalDate.parse(data.getString("date")), data.getString("kind"),
            data.getLong("cents"), data.optString("category"), data.optString("note"), data.optInt("version"),
            data.optString("createdAt").takeIf(String::isNotBlank)?.let { runCatching { Instant.parse(it) }.getOrNull() },
        )
    }
}

internal fun List<Entry>.inTimelineOrder(zone: ZoneId): List<Entry> = sortedWith(
    compareByDescending<Entry> { it.date }.thenByDescending { it.timeOnDate(zone) }
        .thenByDescending { it.createdAt }.thenByDescending { it.id },
)

internal data class CategorySnapshot(val name: String, val type: String) {
    fun body() = json("name" to name, "type" to type)
}

internal data class Pending(
    val entry: Entry,
    val key: String,
    val categorySnapshot: CategorySnapshot? = null,
    val recoverCategory: Boolean = false,
) {
    fun body() = json("entry" to entry.body().apply {
        entry.createdAt?.let { put("createdAt", it.toString()) }
    }, "key" to key).apply {
        if (recoverCategory) put("recoverCategory", true)
        categorySnapshot?.let { put("categorySnapshot", it.body()) }
    }

    fun requestBody() = entry.body().apply {
        if (recoverCategory) put("categorySnapshot", categorySnapshot?.body() ?: JSONObject.NULL)
    }

    companion object {
        fun read(data: JSONObject) = Pending(
            Entry.read(data.getJSONObject("entry")),
            data.getString("key"),
            data.optJSONObject("categorySnapshot")?.let { CategorySnapshot(it.getString("name"), it.getString("type")) },
            data.optBoolean("recoverCategory"),
        )
    }
}

internal data class Session(
    val userId: String, val username: String, val access: String, val refresh: String,
    val role: String, val displayName: String? = null, val accountNumber: String? = null,
    val expiresAt: Long = 0,
) {
    val profileName: String get() = displayName ?: username

    fun body() = json("userId" to userId, "username" to username, "accessToken" to access,
        "refreshToken" to refresh, "role" to role).apply {
        displayName?.let { put("displayName", it) }
        accountNumber?.let { put("accountNumber", it) }
        put("expiresAt", expiresAt)
    }

    companion object {
        fun read(data: JSONObject): Session {
            if (data.optBoolean("demo")) throw LoginRequired("请使用正式账号登录")
            return Session(data.getString("userId"), data.getString("username"),
                data.getString("accessToken"), data.getString("refreshToken"),
                data.optString("role", "user"), readDisplayName(data), readAccountNumber(data), data.optLong("expiresAt"))
        }

        fun readDisplayName(data: JSONObject) = (data.opt("displayName") as? String)?.takeIf(String::isNotBlank)

        fun readAccountNumber(data: JSONObject) = (data.opt("accountNumber") as? String)?.takeIf {
            it.length >= 8 && it.first() in '1'..'9' && it.all { digit -> digit in '0'..'9' }
        }
    }
}

internal data class LedgerQuery(val month: YearMonth, val kind: String = "", val category: String = "", val search: String = "",
    val day: LocalDate? = null,
) {
    fun matches(entry: Entry): Boolean = YearMonth.from(entry.date) == month && (day == null || day == entry.date) &&
        (kind.isBlank() || kind == entry.kind) && (category.isBlank() || category == entry.category) &&
        entry.note.contains(search, ignoreCase = true)

    fun params() = linkedMapOf("start" to (day ?: month.atDay(1)).toString(), "end" to (day ?: month.atEndOfMonth()).toString(),
        "kind" to kind, "category" to category, "q" to search)
}
