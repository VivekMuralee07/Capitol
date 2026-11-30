package com.capitol.app

import com.capitol.app.data.market.MoversMarket
import com.capitol.app.data.market.YahooFinanceDataSource
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Whole-market top movers via Yahoo's screener (the request yfinance's `yf.screen` sends). */
class MarketMoversTest {
    private fun screenerBody(vararg q: Pair<String, Double>) = """{"finance":{"result":[{"count":${q.size},"quotes":[${
        q.joinToString { (s, pct) -> """{"symbol":"$s","shortName":"$s Inc","regularMarketPrice":100.0,"regularMarketChange":${pct},"regularMarketChangePercent":$pct,"currency":"USD","marketState":"REGULAR"}""" }
    }]}],"error":null}}"""

    @Test fun queryMatchesYahooDayGainersFilters() {
        val us = YahooFinanceDataSource.screenerQuery(MoversMarket.US, gainers = true, count = 25).toString()
        assertTrue(us, us.contains(""""sortField":"percentchange"""") && us.contains(""""sortType":"DESC""""))
        assertTrue(us, us.contains("""{"operator":"EQ","operands":["region","us"]}"""))
        assertTrue(us, us.contains("""{"operator":"GT","operands":["percentchange",0]}"""))
        assertTrue(us, us.contains("""{"operator":"GTE","operands":["intradaymarketcap",2000000000]}"""))
        val india = YahooFinanceDataSource.screenerQuery(MoversMarket.INDIA, gainers = false, count = 25).toString()
        assertTrue(india, india.contains(""""sortType":"ASC"""") && india.contains("""["region","in"]""") && india.contains("""["exchange","NSI"]"""))
        assertTrue(india, india.contains("""{"operator":"LT","operands":["percentchange",0]}"""))
    }

    @Test fun fetchesGainersAndLosersWithCrumb() = runBlocking {
        MockWebServer().use { server ->
            val posts = mutableListOf<String>()
            var crumbs = 0
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.startsWith("/cookie") -> MockResponse().setHeader("Set-Cookie", "A3=x; Path=/")
                        path.startsWith("/v1/test/getcrumb") -> { crumbs++; MockResponse().setBody("crumb$crumbs") }
                        path.startsWith("/v1/finance/screener") && request.method == "POST" -> {
                            // First call: stale crumb → 401, then a fresh crumb works.
                            if ("crumb=crumb1" in path) return MockResponse().setResponseCode(401)
                            val body = request.body.readUtf8()
                            posts += body
                            val sort = Json.parseToJsonElement(body).jsonObject["sortType"]!!.jsonPrimitive.content
                            MockResponse().setHeader("Content-Type", "application/json").setBody(
                                if (sort == "DESC") screenerBody("MRVL" to 9.4, "SMCI" to 6.1) else screenerBody("INTC" to -5.2))
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            val yahoo = YahooFinanceDataSource(OkHttpClient(), server.url("/").toString().trimEnd('/'), server.url("/cookie").toString())
            val (g, l) = yahoo.dayMovers(MoversMarket.US)
            assertEquals(listOf("MRVL", "SMCI"), g.map { it.symbol })
            assertEquals(9.4, g.first().changePercent, 0.0)
            assertEquals("MRVL Inc", g.first().name)
            assertEquals("INTC", l.single().symbol)
            assertEquals(2, posts.size)
        }
    }

    @Test fun parsesEmptyOrOddResponses() {
        val y = YahooFinanceDataSource(OkHttpClient())
        assertTrue(y.parseScreener("""{"finance":{"result":null,"error":{"code":"Bad Request"}}}""").isEmpty())
        assertTrue(y.parseScreener("""{"finance":{"result":[{"quotes":[{"symbol":"NOPRICE"}]}]}}""").isEmpty())
    }

    @Test fun usTierQueriesUseDollarRanges() {
        val mid = YahooFinanceDataSource.screenerQuery(MoversMarket.US, true, 25, com.capitol.app.data.market.CapTier.MID).toString()
        assertTrue(mid, mid.contains("""{"operator":"GTE","operands":["intradaymarketcap",2000000000]}""") &&
            mid.contains("""{"operator":"LT","operands":["intradaymarketcap",10000000000]}"""))
        val large = YahooFinanceDataSource.screenerQuery(MoversMarket.US, false, 25, com.capitol.app.data.market.CapTier.LARGE).toString()
        assertTrue(large, large.contains("""["intradaymarketcap",10000000000]""") && !large.contains(""""LT","operands":["intradaymarketcap""""))
        val small = YahooFinanceDataSource.screenerQuery(MoversMarket.US, true, 25, com.capitol.app.data.market.CapTier.SMALL).toString()
        assertTrue(small, small.contains("""["intradaymarketcap",300000000]""") && small.contains("""["dayvolume",100000]"""))
    }

    @Test fun indiaRanksBySizeAndSlicesTiers() {
        val rq = YahooFinanceDataSource.rankQuery(MoversMarket.INDIA, 250, 250).toString()
        assertTrue(rq, rq.contains(""""sortField":"intradaymarketcap"""") && rq.contains(""""offset":250""") && rq.contains("""["exchange","NSI"]"""))
        // 500 companies, largest first; % change = rank-dependent so each tier has known movers.
        val ranked = (0 until 500).map { i ->
            com.capitol.app.data.live.LiveQuote("S$i.NS", 100.0, 0.0, if (i % 2 == 0) (i % 37).toDouble() + 0.1 else -((i % 41).toDouble() + 0.1))
        }
        val (g, l) = YahooFinanceDataSource.tierSlice(ranked, com.capitol.app.data.market.CapTier.MID, 5)
        val rank = { s: String -> s.removePrefix("S").removeSuffix(".NS").toInt() }
        assertTrue((g + l).all { rank(it.symbol) in 100..249 })
        assertEquals(5, g.size); assertTrue(g.zipWithNext().all { (a, b) -> a.changePercent >= b.changePercent })
        assertTrue(l.all { it.changePercent < 0 }); assertTrue(l.zipWithNext().all { (a, b) -> a.changePercent <= b.changePercent })
        val (gl, _) = YahooFinanceDataSource.tierSlice(ranked, com.capitol.app.data.market.CapTier.LARGE, 25)
        assertTrue(gl.all { rank(it.symbol) < 100 })
        val (gs, _) = YahooFinanceDataSource.tierSlice(ranked, com.capitol.app.data.market.CapTier.SMALL, 25)
        assertTrue(gs.all { rank(it.symbol) in 250..499 })
    }

    @Test fun indiaCapMoversFetchTwoRankPages() = runBlocking {
        MockWebServer().use { server ->
            val offsets = mutableListOf<Int>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.startsWith("/cookie") -> MockResponse()
                        path.startsWith("/v1/test/getcrumb") -> MockResponse().setBody("c1")
                        path.startsWith("/v1/finance/screener") -> {
                            val off = Json.parseToJsonElement(request.body.readUtf8()).jsonObject["offset"]!!.jsonPrimitive.content.toInt()
                            offsets += off
                            // Page 1: ranks 0–249, page 2: 250–499. Rank 120 (mid) and 300 (small) are the big movers.
                            val rows = (off until off + 250).map { r -> "R$r" to when (r) { 5 -> 3.0; 120 -> 8.5; 300 -> 12.0; 130 -> -6.0; else -> 0.0 } }
                            MockResponse().setHeader("Content-Type", "application/json").setBody(screenerBody(*rows.toTypedArray()))
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            val yahoo = YahooFinanceDataSource(OkHttpClient(), server.url("/").toString().trimEnd('/'), server.url("/cookie").toString())
            val (mg, ml) = yahoo.capMovers(MoversMarket.INDIA, com.capitol.app.data.market.CapTier.MID)
            assertEquals("R120", mg.first().symbol); assertEquals("R130", ml.single().symbol)
            assertEquals(listOf(0, 250), offsets)
            // Second tier uses the cached ranking: no new requests.
            val (sg, _) = yahoo.capMovers(MoversMarket.INDIA, com.capitol.app.data.market.CapTier.SMALL)
            assertEquals("R300", sg.single().symbol)
            assertEquals("R5", yahoo.capMovers(MoversMarket.INDIA, com.capitol.app.data.market.CapTier.LARGE).first.single().symbol)
            assertEquals(2, offsets.size)
        }
    }
}
