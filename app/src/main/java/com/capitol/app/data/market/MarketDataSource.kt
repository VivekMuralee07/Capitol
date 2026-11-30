package com.capitol.app.data.market

interface MarketDataSource {
    suspend fun history(symbol: String, range: ChartRange): PriceSeries
    suspend fun search(query: String): List<SymbolMatch>
    suspend fun fundamentals(symbol: String): Fundamentals
    suspend fun news(symbol: String): List<NewsItem>
    /** Latest price + day change for many symbols in one go. */
    suspend fun quotes(symbols: List<String>): List<com.capitol.app.data.live.LiveQuote>
}

class MarketDataException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** A whole market for the day's top movers (Yahoo screener region + exchanges). */
enum class MoversMarket(val label: String, val region: String, val exchanges: List<String>, val minPrice: Double) {
    INDIA("India (NSE)", "in", listOf("NSI"), 5.0),
    US("US", "us", emptyList(), 5.0),
}

/**
 * Market-cap tier for top movers.
 *  - India (SEBI/AMFI ranking): large = top 100 companies by market cap, mid = 101–250, small = 251–500.
 *  - US (common cut-offs): large ≥ $10B, mid $2B–$10B, small $300M–$2B.
 */
enum class CapTier(val label: String, val short: String, val indiaRanks: IntRange, val usMin: Long, val usMax: Long?) {
    LARGE("Large cap", "Large", 0..99, 10_000_000_000L, null),
    MID("Mid cap", "Mid", 100..249, 2_000_000_000L, 10_000_000_000L),
    SMALL("Small cap", "Small", 250..499, 300_000_000L, 2_000_000_000L);

    fun describe(market: MoversMarket): String = when (market) {
        MoversMarket.INDIA -> when (this) { LARGE -> "Top 100 NSE companies by market cap"; MID -> "Ranks 101–250 by market cap"; SMALL -> "Ranks 251–500 by market cap" }
        MoversMarket.US -> when (this) { LARGE -> "Market cap ≥ \$10B"; MID -> "Market cap \$2B–\$10B"; SMALL -> "Market cap \$300M–\$2B" }
    }
}
