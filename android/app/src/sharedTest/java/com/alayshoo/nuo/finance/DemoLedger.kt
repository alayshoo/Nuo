package com.alayshoo.nuo.finance

import com.alayshoo.nuo.ui.theme.Series
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.math.exp
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Four years of made-up but plausible money, so the Finance tab has
 * something to draw before there is a real ledger. Seeded, so every run
 * (and every screenshot) gets the same numbers.
 */
object DemoLedger {

    val today: LocalDate = LocalDate.of(2026, 12, 4)
    private val start: LocalDate = LocalDate.of(2023, 1, 2)

    val ledger: Ledger by lazy { build() }

    /**
     * The demo with a second broker holding many positions: a dozen stocks,
     * two bonds and its cash, the way a real portfolio fills the pickers.
     */
    val broad: Ledger by lazy {
        val l = ledger
        val bonds = AssetClass(8, "Bonds", Series.Cobalt, sortOrder = 3)
        val degiro = Institution(6, "DEGIRO", InstitutionType.Broker)
        var id = 100L
        val held = mutableListOf<Triple<Product, Double, Int?>>()
        fun add(inst: Long, cls: Long, name: String, value: Double, identifier: String = "", currency: String = "EUR", units: Int? = null) {
            held += Triple(Product(id++, inst, cls, name, currency = currency, identifier = identifier), value, units)
        }
        add(6, 1, "Cash", 2_140.0)
        add(6, 8, "Dutch Government Bond Jan. 2037", 5_000.0, "NL0012818504")
        add(6, 8, "German Bund 2034", 3_200.0, "DE0001102580")
        listOf(Triple("ASML", 4_210.0, 6), Triple("SAP", 2_380.0, 11), Triple("SHELL", 1_905.0, 60), Triple("INGA", 1_220.0, 75), Triple("AIR", 1_610.0, 11), Triple("SIE", 1_480.0, 8), Triple("KPN", 640.0, 180), Triple("BBVA", 910.0, 95))
            .forEach { (t, v, n) -> add(6, 3, t, v, t, units = n) }
        listOf(Triple("NVDA", 3_050.0, 22), Triple("MSFT", 2_760.0, 7), Triple("AMZN", 1_330.0, 6), Triple("GOOGL", 1_190.0, 7))
            .forEach { (t, v, n) -> add(6, 3, t, v, t, currency = "USD", units = n) }
        add(3, 1, "T212 Card", 820.0)
        val snaps = held.map { (p, v, n) -> Snapshot(p.id, today.minusDays(4), money(v), n?.toBigDecimal()) }
        GoalMath.recompute(
            l.copy(
                institutions = l.institutions + degiro,
                assetClasses = (l.assetClasses + bonds).sortedBy { it.sortOrder },
                products = l.products + held.map { it.first },
                snapshots = l.snapshots + snaps,
            ),
        )
    }

    private fun money(v: Double) = BigDecimal(v).setScale(2, RoundingMode.HALF_UP)

    private fun build(): Ledger {
        val institutions = listOf(
            Institution(1, "Millennium", InstitutionType.Bank),
            Institution(2, "Revolut", InstitutionType.Bank),
            Institution(3, "Trading 212", InstitutionType.Broker),
            Institution(4, "Coinbase", InstitutionType.Exchange),
            Institution(5, "Ageas", InstitutionType.Pension),
        )
        val assetClasses = listOf(
            AssetClass(1, "Cash", Series.Teal, sortOrder = 0),
            AssetClass(2, "ETFs", Series.Saffron, sortOrder = 1),
            AssetClass(3, "Stocks", Series.Magenta, sortOrder = 2),
            AssetClass(4, "Crypto", Series.Violet, sortOrder = 3),
            AssetClass(5, "Pension", Series.Jade, sortOrder = 4),
            AssetClass(6, "Credit", Series.Coral, isLiability = true, sortOrder = 5),
        )
        val products = listOf(
            Product(1, 1, 1, "Current account", identifier = "PT50 ···· 4821"),
            Product(2, 2, 1, "Savings vault"),
            Product(3, 3, 2, "Vanguard FTSE All-World", identifier = "VWCE"),
            // Bought and held in dollars, so the demo has something to convert.
            Product(4, 3, 3, "Stocks portfolio", currency = "USD"),
            Product(5, 4, 4, "Bitcoin", identifier = "BTC"),
            Product(6, 5, 5, "PPR Ageas Ações"),
            Product(7, 1, 6, "Credit card", identifier = "···· 0917"),
        )

        val categories = mutableListOf<Category>()
        var nextId = 1L
        fun top(name: String, kind: FlowKind, series: Series, vararg subs: String): Map<String, Long> {
            val id = nextId++
            categories += Category(id, name, kind, series)
            return mapOf(name to id) + subs.associateWith { sub ->
                val subId = nextId++
                categories += Category(subId, sub, kind, series, parentId = id)
                subId
            }
        }
        val cat = buildMap {
            putAll(top("Home", FlowKind.Expense, Series.Teal, "Rent", "Utilities", "Internet"))
            putAll(top("Food", FlowKind.Expense, Series.Saffron, "Groceries", "Eating out", "Takeaway"))
            putAll(top("Transport", FlowKind.Expense, Series.Magenta, "Fuel", "Public transport"))
            putAll(top("Leisure", FlowKind.Expense, Series.Violet, "Subscriptions", "Travel", "Going out"))
            putAll(top("Health", FlowKind.Expense, Series.Jade, "Gym", "Pharmacy"))
            putAll(top("Shopping", FlowKind.Expense, Series.Cobalt, "Clothes", "Electronics"))
            putAll(top("Salary", FlowKind.Income, Series.Teal))
            putAll(top("Freelance", FlowKind.Income, Series.Saffron))
        }

        val rnd = Random(42)
        fun gauss(): Double = (1..6).sumOf { rnd.nextDouble() } - 3.0

        // Weekly values for each product: cash drifts, markets take a random walk with drift.
        val snapshots = mutableListOf<Snapshot>()
        val values = doubleArrayOf(0.0, 7_200.0, 4_000.0, 9_500.0, 3_200.0, 1_800.0, 6_400.0, 650.0)
        val drift = doubleArrayOf(0.0, 0.0, 0.0, 0.0016, 0.0019, 0.004, 0.0013, 0.0)
        val vol = doubleArrayOf(0.0, 0.0, 0.0, 0.018, 0.03, 0.07, 0.015, 0.0)
        var date = start
        var week = 0
        while (!date.isAfter(today)) {
            values[1] = (values[1] + gauss() * 380).coerceIn(3_500.0, 11_000.0)
            values[2] += 105 + gauss() * 40
            values[3] = values[3] * exp(drift[3] + vol[3] * gauss() / sqrt(0.5)) + 95
            values[4] = values[4] * exp(drift[4] + vol[4] * gauss() / sqrt(0.5)) + if (week % 4 == 0) 120 else 0
            values[5] = (values[5] * exp(drift[5] + vol[5] * gauss() / sqrt(0.5))).coerceAtLeast(400.0)
            values[6] = values[6] * exp(drift[6] + vol[6] * gauss() / sqrt(0.5)) + if (week % 4 == 0) 150 else 0
            values[7] = (values[7] + gauss() * 260).coerceIn(120.0, 2_100.0)
            // The current account's balances come from its transactions, below.
            for (p in 2..7) snapshots += Snapshot(p.toLong(), date, money(values[p]))
            date = date.plusWeeks(1)
            week++
        }

        // Monthly life: pay in, bills out, a handful of everyday spending.
        val txs = mutableListOf<Transaction>()
        var txId = 1L
        fun tx(day: LocalDate, amount: Double, description: String, category: String?, kind: TxKind = if (amount < 0) TxKind.Expense else TxKind.Income, product: Long = 1) {
            if (day.isAfter(today)) return
            txs += Transaction(txId++, product, day, money(amount), description, kind, categoryId = category?.let { cat.getValue(it) })
        }
        var month = start.withDayOfMonth(1)
        while (!month.isAfter(today)) {
            val len = month.lengthOfMonth()
            fun on(day: Int) = month.withDayOfMonth(day.coerceIn(1, len))
            fun anyDay() = on(1 + rnd.nextInt(len))
            val raise = 1.0 + 0.04 * (month.year - start.year)
            tx(on(25), 2_850.0 * raise, "Salary", "Salary")
            if (month.monthValue == 12 || month.monthValue == 6) tx(on(20), 1_400.0 * raise, "Holiday allowance", "Salary")
            if (rnd.nextInt(3) == 0) tx(anyDay(), 300.0 + rnd.nextInt(900), "Design work", "Freelance")
            tx(on(1), -950.0 - 50 * (month.year - start.year), "Rent", "Rent")
            tx(on(8), -(70.0 + rnd.nextInt(60)), "EDP electricity", "Utilities")
            tx(on(12), -35.0, "MEO fibre", "Internet")
            repeat(6 + rnd.nextInt(4)) { tx(anyDay(), -(22.0 + rnd.nextInt(70)), listOf("Continente", "Pingo Doce", "Lidl", "Mercadona").random(rnd), "Groceries") }
            repeat(2 + rnd.nextInt(4)) { tx(anyDay(), -(14.0 + rnd.nextInt(50)), listOf("Taberna da Rua", "Sushi Bar", "Pizzaria Lisboa", "Café Central").random(rnd), "Eating out") }
            repeat(1 + rnd.nextInt(4)) { tx(anyDay(), -(11.0 + rnd.nextInt(20)), listOf("Uber Eats", "Glovo", "Bolt Food").random(rnd), "Takeaway") }
            repeat(2) { tx(anyDay(), -(48.0 + rnd.nextInt(25)), "Galp", "Fuel") }
            tx(on(2), -40.0, "Navegante pass", "Public transport")
            tx(on(5), -10.99, "Spotify", "Subscriptions")
            tx(on(14), -13.99, "Netflix", "Subscriptions")
            if (month.monthValue in listOf(4, 8, 12)) tx(on(10), -(380.0 + rnd.nextInt(700)), listOf("TAP Air Portugal", "Booking.com", "Airbnb").random(rnd), "Travel")
            repeat(rnd.nextInt(3)) { tx(anyDay(), -(15.0 + rnd.nextInt(45)), "Bar Lounge", "Going out") }
            tx(on(3), -34.9, "Fitness Hut", "Gym")
            if (rnd.nextInt(2) == 0) tx(anyDay(), -(6.0 + rnd.nextInt(30)), "Farmácia", "Pharmacy")
            if (rnd.nextInt(2) == 0) tx(anyDay(), -(25.0 + rnd.nextInt(90)), listOf("Zara", "Uniqlo", "Decathlon").random(rnd), "Clothes")
            if (rnd.nextInt(6) == 0) tx(anyDay(), -(80.0 + rnd.nextInt(600)), listOf("Worten", "Fnac", "Apple").random(rnd), "Electronics")
            tx(on(28), 1.0 + rnd.nextInt(12), "Interest", null, TxKind.Interest, product = 2)
            if (month.monthValue % 3 == 0) tx(on(15), 12.0 + rnd.nextInt(40), "VWCE distribution", null, TxKind.Dividend, product = 3)
            month = month.plusMonths(1)
        }

        // The current account's statements agree with its transactions, as a real bank's do: each
        // week's balance is what came in and went out, and what is left over each month moves to savings.
        run {
            var balance = 7_200.0
            val current = txs.filter { it.productId == 1L }.sortedBy { it.date }
            var i = 0
            var day = start
            while (!day.isAfter(today)) {
                while (i < current.size && !current[i].date.isAfter(day)) { balance += current[i].amount.toDouble(); i++ }
                if (day.dayOfMonth == 26 && balance > 7_000) {
                    val out = kotlin.math.floor((balance - 6_500) / 100) * 100
                    txs += Transaction(txId++, 1, day, money(-out), "To savings", TxKind.Transfer)
                    balance -= out
                }
                if (day.dayOfWeek == start.dayOfWeek) snapshots += Snapshot(1, day, money(balance))
                day = day.plusDays(1)
            }
        }

        val records = listOf(
            Record(
                6, LocalDateTime.of(2026, 12, 3, 21, 14), "Added 38 transactions from Millennium's November statement", added = 38,
                source = "millennium-2026-11.pdf, in “November bank statement”",
                details = listOf("+ 25 Nov · Salary · +€3,206.70", "+ 1 Nov · Rent · −€1,100.00", "+ 8 Nov · EDP electricity · −€94.00", "+ 12 Nov · MEO fibre · −€35.00", "and 34 more"),
            ),
            Record(
                5, LocalDateTime.of(2026, 12, 3, 21, 9), "Recorded Trading 212 balances on 30 November", added = 2,
                source = "Screenshot, in “November bank statement”",
                details = listOf("+ Vanguard FTSE All-World · €36,734", "+ Stocks portfolio · €9,912"),
            ),
            Record(
                4, LocalDateTime.of(2026, 11, 22, 10, 2), "Recategorised 6 transactions from Eating out to Takeaway", edited = 6,
                source = "“Why is my food spending so high?”",
                details = listOf("~ 3 Nov · Uber Eats · Eating out → Takeaway", "~ 9 Nov · Glovo · Eating out → Takeaway", "~ 14 Nov · Bolt Food · Eating out → Takeaway", "and 3 more"),
            ),
            Record(
                3, LocalDateTime.of(2026, 11, 4, 19, 40), "Added 41 transactions from Millennium's October statement", added = 41,
                source = "millennium-2026-10.pdf, in “October statement”",
                details = listOf("+ 25 Oct · Salary · +€3,206.70", "+ 1 Oct · Rent · −€1,100.00", "and 39 more"),
            ),
            Record(
                2, LocalDateTime.of(2026, 11, 4, 19, 33), "Corrected the Bitcoin balance on 31 October", edited = 1,
                source = "“My Bitcoin looks off for October”",
                details = listOf("~ Bitcoin · 31 Oct · €7,480 → €6,912"),
            ),
            Record(
                1, LocalDateTime.of(2026, 10, 30, 8, 51), "Removed a duplicated rent payment", removed = 1, reverted = true,
                source = "“Rent shows up twice in October”",
                details = listOf("− 1 Oct · Rent · −€1,100.00"),
            ),
        )

        val fx = fx()
        // Goals are fed by accounts: shares of what they hold now, so the figures fit whatever the
        // snapshots come to. Savings is promised a little more than it holds, to show the warning.
        fun latest(id: Long) = snapshots.filter { it.productId == id }.maxBy { it.date }.value
        fun share(id: Long, f: Double) = money(latest(id).toDouble() * f)
        fun source(id: Long, product: Long, amount: BigDecimal) = GoalSource(id, product, amount, products.first { it.id == product }.currency, null)
        val goals = listOf(
            Goal(1, "House deposit", money(60_000.0), BigDecimal.ZERO, Series.Teal, sources = listOf(source(1, 2, share(2, 0.75)), source(2, 4, money(6_000.0)))),
            Goal(2, "Retirement", money(400_000.0), BigDecimal.ZERO, Series.Jade, sources = listOf(source(3, 6, latest(6)), source(4, 3, share(3, 0.5)))),
            Goal(3, "Japan trip", money(4_500.0), BigDecimal.ZERO, Series.Magenta, sources = listOf(source(5, 2, share(2, 0.35)))),
            Goal(4, "Winter jacket", money(240.0), BigDecimal.ZERO, Series.Saffron, sources = listOf(source(6, 1, money(180.0)))),
            Goal(5, "New York trip", money(3_000.0), BigDecimal.ZERO, Series.Violet, currency = "USD"),
        )

        return GoalMath.recompute(Ledger(institutions, assetClasses, categories, products, snapshots, txs, records, today, goals, fx = fx))
    }

    /**
     * The ECB's currencies at about their late-2026 rates, per 1 EUR, and the
     * dollar day by day from the start, drifting as it does.
     */
    private fun fx(): Fx {
        val latest = mapOf(
            "EUR" to "1", "USD" to "1.1642", "GBP" to "0.8731", "CHF" to "0.9372", "JPY" to "180.42", "SEK" to "10.987",
            "NOK" to "11.783", "DKK" to "7.4691", "PLN" to "4.2281", "CZK" to "24.236", "HUF" to "384.9", "RON" to "5.0923",
            "BGN" to "1.9558", "ISK" to "147.2", "TRY" to "49.21", "CAD" to "1.6214", "AUD" to "1.7702", "NZD" to "2.0193",
            "BRL" to "6.2014", "MXN" to "21.331", "CNY" to "8.2507", "HKD" to "9.0521", "SGD" to "1.5108", "KRW" to "1705.3",
            "INR" to "104.52", "IDR" to "19402", "MYR" to "4.8516", "PHP" to "68.41", "THB" to "37.52", "ILS" to "3.7805",
            "ZAR" to "20.114",
        ).mapValues { BigDecimal(it.value) }
        val usd = generateSequence(start) { it.plusDays(1) }.takeWhile { !it.isAfter(today) }
            .filter { it.dayOfWeek.value <= 5 }
            .associateWith { d ->
                val t = java.time.temporal.ChronoUnit.DAYS.between(start, d).toDouble()
                BigDecimal(1.10 + 0.05 * kotlin.math.sin(t / 140.0) + 0.012 * kotlin.math.sin(t / 23.0)).setScale(4, RoundingMode.HALF_UP)
            }
        return Fx(today, latest + ("USD" to usd.getValue(usd.keys.max())), mapOf("USD" to usd))
    }
}
