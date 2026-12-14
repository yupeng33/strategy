package com.strategy.arbitrage.common.constant;

import com.strategy.arbitrage.model.FundingRate;
import com.strategy.arbitrage.model.TickerLimit;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class StaticConstant {
    public static volatile Map<String, FundingRate> binanceFunding = new ConcurrentHashMap<>();
    public static volatile Map<String, FundingRate> okxFunding = new ConcurrentHashMap<>();
    public static volatile Map<String, FundingRate> bitgetFunding = new ConcurrentHashMap<>();

    public static volatile Map<String, Double> binancePrice = new ConcurrentHashMap<>();
    public static volatile Map<String, Double> okxPrice = new ConcurrentHashMap<>();
    public static volatile Map<String, Double> bitgetPrice = new ConcurrentHashMap<>();

    /** 各所合约持仓总量（USD）。OKX、Bitget 每轮整体刷新；币安按需逐个查询，每轮清空重来 */
    public static volatile Map<String, Double> binanceOi = new ConcurrentHashMap<>();
    public static volatile Map<String, Double> okxOi = new ConcurrentHashMap<>();
    public static volatile Map<String, Double> bitgetOi = new ConcurrentHashMap<>();

    public static volatile Map<String, TickerLimit> bnSymbolFilters = new ConcurrentHashMap<>();
    public static volatile Map<String, TickerLimit> bgSymbolFilters = new ConcurrentHashMap<>();
    public static volatile Map<String, TickerLimit> okxSymbolFilters = new ConcurrentHashMap<>();

    public static volatile boolean initFlag = false;
}
