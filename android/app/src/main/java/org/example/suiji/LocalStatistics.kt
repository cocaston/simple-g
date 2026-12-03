package org.example.suiji

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger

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

    val names = categories.associate { it.id to it.name }
    fun groups(income: Boolean): JSONArray {
        val values = records.filter { if (income) it.kind == "income" else it.kind == "expense" || it.kind == "refund" }
            .groupBy { record ->
                val name = names[record.category] ?: "未分类"
                if (!income && level == "parent") name.substringBefore('/').trim() else name
            }
        return JSONArray(values.map { (name, rows) ->
            val amount = rows.fold(BigInteger.ZERO) { total, entry ->
                total + BigInteger.valueOf(if (entry.kind == "refund") -entry.cents else entry.cents)
            }
            json("name" to name, "amount" to amount.toString(), "count" to rows.size,
                "ids" to JSONArray(rows.map(Entry::category).distinct()))
        }.sortedByDescending { it.exact("amount") })
    }

    val trend = records.groupBy { it.date.toString().let { date -> if (period == "month") date.take(7) else date } }
        .toSortedMap().map { (date, rows) -> rows.totals().put("date", date) }
    return json("totals" to records.totals(), "expenseGroups" to groups(false), "incomeGroups" to groups(true),
        "trend" to JSONArray(trend))
}
