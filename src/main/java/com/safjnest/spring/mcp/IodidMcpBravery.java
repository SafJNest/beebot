package com.safjnest.spring.mcp;

import static com.safjnest.spring.mcp.IodidMcpResponse.*;

import java.util.Map;

import org.springframework.ai.mcp.annotation.McpTool;

import com.fasterxml.jackson.core.type.TypeReference;
import com.safjnest.exception.Exception;
import com.safjnest.lol.model.BraveryBuild;
import com.safjnest.lol.model.ChaosLevel;
import com.safjnest.lol.service.BraveryService;
import com.safjnest.spring.controller.lol.LolApiParameters;
import com.safjnest.spring.mcp.IodidMcpTool.Arguments;
import com.safjnest.utils.JsonCodec;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;

public final class IodidMcpBravery {

    private static final TypeReference<Map<String, Object>> OBJECT_MAP = new TypeReference<>() {};

    private final BraveryService bravery = new BraveryService();

    @McpTool(name = "generate_bravery_build",
        description = "Generate a deterministic Ultimate Bravery build. The same seed, champion, role, chaos and patch always return the same build. Returns item, rune and summoner spell IDs, the seed and a shareable Iodid URL.")
    public CallToolResult generateTool(CallToolRequest request) {
        return toolResult(request, this::generate);
    }

    private Map<String, Object> generate(Arguments args) {
        Integer champion = args.has("champion") ? IodidMcpChampions.requiredChampion(args.text("champion")).getId() : null;
        LaneType role = LolApiParameters.role(args.text("role"));
        ChaosLevel chaos = args.has("chaos") ? ChaosLevel.valueOf(args.text("chaos")) : ChaosLevel.STANDARD;
        Long seed = args.has("seed") ? args.longValue("seed") : null;

        BraveryBuild build;
        try {
            build = bravery.generate(new BraveryService.Options(champion, role, chaos, seed, args.text("patch")));
        } catch (Exception failure) {
            if (failure.getType() == Exception.Type.NOT_FOUND || failure.getType() == Exception.Type.UNAVAILABLE)
                throw new Missing(failure.getCode(), failure.getMessage());
            throw failure;
        }

        return fields("build", JsonCodec.fromJson(JsonCodec.toJson(build), OBJECT_MAP), "url", url(build));
    }

    // ============================================================================

    private static String url(BraveryBuild build) {
        return SITE + "/bravery?champion=" + build.championId() + "&role=" + build.role() + "&chaos=" + build.chaos()
            + "&seed=" + build.seed() + "&patch=" + build.patch();
    }
}
