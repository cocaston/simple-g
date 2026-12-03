package org.example.suiji

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.time.ZoneId

private fun Entry.statisticsKind() = if (kind == "refund") "expense" else kind

private fun Entry.statisticsAmount() = BigInteger.valueOf(if (kind == "refund") -cents else cents)

private fun Category?.statisticsName(level: String): String = when {
    this == null -> "未分类"
    level == "parent" -> parentName
    else -> name
}

internal data class CategoryHistory(val amounts: List<BigInteger>, val entries: List<Entry>)

internal fun categoryPercentage(amount: BigInteger, total: BigInteger): String {
    if (amount.signum() < 0 || total.signum() <= 0) return "—"
    if (amount.signum() > 0 && amount * BigInteger.valueOf(1_000) < total) return "<0.1%"
    val percentage = BigDecimal(amount).movePointRight(2).divide(BigDecimal(total), 1, RoundingMode.HALF_UP)
    return percentage.stripTrailingZeros().toPlainString() + "%"
}

internal fun categoryHistory(records: List<Entry>, categories: List<Category>, year: Int, kind: String,
    name: String, level: String, zone: ZoneId,
): CategoryHistory {
    val byId = categories.associateBy(Category::id)
    val entries = records.filter {
        it.date.year == year && it.statisticsKind() == kind && byId[it.category].statisticsName(level) == name
    }.inTimelineOrder(zone)
    val amounts = MutableList(12) { BigInteger.ZERO }
    entries.forEach { entry -> amounts[entry.date.monthValue - 1] += entry.statisticsAmount() }
    return CategoryHistory(amounts, entries)
}

internal fun localStatistics(records: List<Entry>, categories: List<Category>, period: String, level: String): JSONObject {
    fun List<Entry>.sumCents() = fold(BigInteger.ZERO) { total, entry -> total + BigInteger.valueOf(entry.cents) }
    fun List<Entry>.totals(): JSONObject {
        val grouped = groupBy(Entry::kind)
        val income = grouped["income"].orEmpty().sumCents()
        val spending = grouped["expense"].orEmpty().sumCents()
        val refunds = grouped["refund"].orEmpty().sumCents()
        return json("income" to income.toString(), "expense" to (spending - refunds).toString(),
            "refund" to refunds.toString(), "net" to (income - spending + refunds).toString(),
            "count" to (size - grouped["transfer"].orEmpty().size))
    }

    val byId = categories.associateBy(Category::id)
    fun groups(kind: String): JSONArray {
        val values = records.filter { it.statisticsKind() == kind }
            .groupBy { byId[it.category].statisticsName(level) }
        return JSONArray(values.map { (name, rows) ->
            val amount = rows.fold(BigInteger.ZERO) { total, entry -> total + entry.statisticsAmount() }
            json("name" to name, "amount" to amount.toString(), "count" to rows.size,
                "ids" to JSONArray(rows.map(Entry::category).distinct()))
        }.sortedByDescending { it.exact("amount") })
    }

    val trend = records.groupBy { it.date.toString().let { date -> if (period == "month") date.take(7) else date } }
        .toSortedMap().map { (date, rows) -> rows.totals().put("date", date) }
    return json("totals" to records.totals(), "expenseGroups" to groups("expense"), "incomeGroups" to groups("income"),
        "trend" to JSONArray(trend))
}
