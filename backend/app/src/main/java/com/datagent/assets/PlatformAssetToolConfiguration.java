package com.datagent.assets;

import com.datagent.tool.asset.AssetSearchCursors;
import com.datagent.tool.asset.PlatformAssetClient;
import com.datagent.tool.asset.PlatformAssetTool;
import com.datagent.tool.asset.PlatformAssetTool.Kind;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 注册可由模型调用的平台只读工具。 */
@Configuration(proxyBeanMethods = false)
class PlatformAssetToolConfiguration {
    @Bean PlatformAssetTool searchAssets(PlatformAssetClient client, AssetSearchCursors cursors) {
        return new PlatformAssetTool(client, cursors, Kind.ASSETS);
    }

    @Bean PlatformAssetTool searchMetrics(PlatformAssetClient client, AssetSearchCursors cursors) {
        return new PlatformAssetTool(client, cursors, Kind.METRIC_SEARCH);
    }

    @Bean PlatformAssetTool getMetricDefinition(PlatformAssetClient client, AssetSearchCursors cursors) {
        return new PlatformAssetTool(client, cursors, Kind.DEFINITION);
    }

    @Bean PlatformAssetTool listMetricDimensions(PlatformAssetClient client, AssetSearchCursors cursors) {
        return new PlatformAssetTool(client, cursors, Kind.DIMENSIONS);
    }

    @Bean PlatformAssetTool readResourceSource(PlatformAssetClient client, AssetSearchCursors cursors) {
        return new PlatformAssetTool(client, cursors, Kind.SOURCE);
    }
}
