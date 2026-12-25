package com.shaheer.apexstudio.utils.ai;

import org.json.JSONObject;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

public final class LocalAgentModelProvider implements AgentModelProvider {

    private final LocalAIProvider provider;
    private final String modelId;
    private final LocalAgentCapabilityVerifier verifier;
    private final String conversationId = UUID.randomUUID().toString();
    private final AtomicInteger responseRound = new AtomicInteger();

    public LocalAgentModelProvider(LocalAIProvider provider, String modelId) {
        this(provider, modelId, null);
    }

    LocalAgentModelProvider(LocalAIProvider provider, String modelId,
                            LocalAgentCapabilityVerifier verifier) {
        if (provider == null || modelId == null || modelId.trim().isEmpty()) {
            throw new IllegalArgumentException("A verified local model is required for Agent mode.");
        }
        this.provider = provider;
        this.modelId = modelId;
        this.verifier = verifier;
    }

    @Override
    public Response generate(List<JSONObject> messages, List<JSONObject> tools,
                             TextListener textListener) throws Exception {
        return generate(messages, tools, textListener, false);
    }

    @Override
    public Response generate(List<JSONObject> messages, List<JSONObject> tools,
                             TextListener textListener, boolean requireToolCall)
            throws Exception {
        if (verifier != null) {
            return provider.generateVerificationAgentRound(modelId, messages, tools,
                    conversationId, responseRound.incrementAndGet(), textListener,
                    requireToolCall, verifier);
        }
        return provider.generateAgentRound(modelId, messages, tools, conversationId,
                responseRound.incrementAndGet(), textListener, requireToolCall);
    }

    @Override
    public void cancel() {
        provider.cancelAgentInference();
    }

    @Override
    public String displayName() {
        return "Local AI (LiteRT-LM)";
    }

    @Override
    public boolean usesModelAwareContextBudgeting() {
        return true;
    }
}
