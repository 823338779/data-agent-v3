package com.dataagent.tool.web;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import java.net.URI;
import java.util.Locale;
import java.util.Map;

/** 两家公开搜索服务的请求和响应差异。 */
enum WebSearchProvider {
    TAVILY("Tavily", "https://api.tavily.com/search", "TAVILY_API_KEY", "content"),
    ANYSEARCH("AnySearch", "https://api.anysearch.com/v1/search", "ANYSEARCH_API_KEY", "snippet");

    final String displayName;
    final URI endpoint;
    final String keyName;
    final String snippetField;

    WebSearchProvider(String displayName, String endpoint, String keyName, String snippetField) {
        this.displayName = displayName;
        this.endpoint = URI.create(endpoint);
        this.keyName = keyName;
        this.snippetField = snippetField;
    }

    static WebSearchProvider configured(String name) {
        return switch (name.strip().toLowerCase(Locale.ROOT)) {
            case "tavily" -> TAVILY;
            case "anysearch" -> ANYSEARCH;
            default -> throw new IllegalArgumentException("WEB_SEARCH_PROVIDER 只支持 tavily 或 anysearch。");
        };
    }

    Map<String, Object> request(String query, int limit) {
        return switch (this) {
            case TAVILY -> Map.of("query", query, "max_results", limit, "search_depth", "basic",
                    "include_answer", false, "include_raw_content", false, "auto_parameters", false);
            case ANYSEARCH -> Map.of("query", query, "max_results", limit);
        };
    }

    JSONArray results(JSONObject response) {
        JSONObject payload = response;
        if (this == ANYSEARCH) {
            if (response == null || !(response.get("code") instanceof Integer code) || code != 0
                    || !(response.get("data") instanceof JSONObject data)) {
                throw invalidResponse();
            }
            payload = data;
        }
        if (payload == null || !(payload.get("results") instanceof JSONArray entries)) {
            throw invalidResponse();
        }
        return entries;
    }

    IllegalStateException invalidResponse() {
        return new IllegalStateException(displayName + " 返回了无效的搜索响应。");
    }
}
