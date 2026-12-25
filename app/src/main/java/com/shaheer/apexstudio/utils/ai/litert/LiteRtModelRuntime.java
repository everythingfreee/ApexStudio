package com.shaheer.apexstudio.utils.ai.litert;

import android.os.Build;
import android.os.Process;
import android.util.Log;

import com.shaheer.apexstudio.utils.ai.LocalAIProvider;
import com.shaheer.apexstudio.utils.ai.AgentTokenBudgeter;
import com.google.ai.edge.litertlm.Backend;
import com.google.ai.edge.litertlm.Conversation;
import com.google.ai.edge.litertlm.ConversationConfig;
import com.google.ai.edge.litertlm.Engine;
import com.google.ai.edge.litertlm.EngineConfig;
import com.google.ai.edge.litertlm.Content;
import com.google.ai.edge.litertlm.Message;
import com.google.ai.edge.litertlm.MessageCallback;
import com.google.ai.edge.litertlm.ModelInfo;
import com.google.ai.edge.litertlm.ToolCall;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;
import com.shaheer.apexstudio.utils.ai.AgentModelProvider;

public final class LiteRtModelRuntime implements LocalAIProvider.Runtime {

    private static final String AGENT_LOG_TAG = "ApexLiteRtAgent";

    @Override
    public LiteRtModelMetadata inspect(File modelFile) throws Exception {
        requireSupportedProcess();
        if (modelFile == null || !modelFile.isFile() || !modelFile.canRead()) {
            throw new IllegalArgumentException("The staged model file is missing or unreadable.");
        }
        try (ModelInfo info = ModelInfo.from(modelFile.getAbsolutePath())) {
            return LiteRtModelMetadata.from(info);
        } catch (LinkageError error) {
            throw new IllegalStateException("LiteRT-LM native libraries could not be loaded.", error);
        }
    }

    @Override
    public LocalAIProvider.Engine openCpuEngine(File modelFile) throws Exception {
        requireSupportedProcess();
        Engine engine = null;
        try {
            engine = new Engine(new EngineConfig(modelFile.getAbsolutePath(),
                    new Backend.CPU()));
            engine.initialize();
            return new CpuEngine(engine);
        } catch (Exception exception) {
            closeAfterFailure(engine, exception);
            throw exception;
        } catch (LinkageError error) {
            closeAfterFailure(engine, error);
            throw new IllegalStateException("LiteRT-LM native libraries could not be loaded.", error);
        }
    }

    private void requireSupportedProcess() {
        if (!Process.is64Bit()) {
            throw new IllegalStateException(
                    "LiteRT-LM 0.21.0 requires a 64-bit ARM or x86 process.");
        }
        boolean supported = Arrays.stream(Build.SUPPORTED_64_BIT_ABIS)
                .anyMatch(abi -> "arm64-v8a".equals(abi) || "x86_64".equals(abi));
        if (!supported) {
            throw new IllegalStateException(
                    "LiteRT-LM 0.21.0 has no native library for this device ABI.");
        }
    }

    private void closeAfterFailure(Engine engine, Throwable original) {
        if (engine == null || !engine.isInitialized()) return;
        try {
            engine.close();
        } catch (RuntimeException closeError) {
            original.addSuppressed(closeError);
        }
    }

    private static final class CpuEngine implements LocalAIProvider.Engine {

        private final Engine engine;
        private Conversation conversation;
        private Conversation agentConversation;
        private boolean closed;

        CpuEngine(Engine engine) {
            this.engine = engine;
        }

        @Override
        public void stream(String prompt, LocalAIProvider.EngineListener listener) {
            Conversation current;
            synchronized (this) {
                if (closed) throw new IllegalStateException("The model engine is closed.");
                if (conversation == null) {
                    conversation = engine.createConversation(new ConversationConfig());
                }
                current = conversation;
            }
            try {
                current.sendMessageStream(prompt, new MessageCallback() {
                @Override
                public void onMessage(Message message) {
                    String text = message.toString();
                    if (!text.isEmpty()) listener.onChunk(text);
                }

                @Override
                public void onDone() {
                    closeConversation(current, null, listener);
                }

                @Override
                public void onError(Throwable error) {
                    closeConversation(current, error, listener);
                }
                });
            } catch (RuntimeException exception) {
                closeConversation(current, exception, listener);
                throw exception;
            }
        }

        @Override
        public AgentModelProvider.Response generateAgentRound(
                List<JSONObject> messages, List<JSONObject> tools, int contextTokens,
                int outputTokens, String conversationId, int responseRound,
                boolean requireToolCall, AgentModelProvider.TextListener textListener)
                throws Exception {
            LiteRtAgentProtocol.Request request = LiteRtAgentProtocol.createRequest(messages,
                    tools, contextTokens, outputTokens, conversationId, responseRound,
                    requireToolCall);
            Conversation current;
            synchronized (this) {
                if (closed) throw new IllegalStateException("The model engine is closed.");
                if (agentConversation != null) {
                    throw new IllegalStateException("A local Agent round is already active.");
                }
                if (conversation != null) {
                    closeConversation(conversation);
                    conversation = null;
                }
                current = engine.createConversation(request.config);
                agentConversation = current;
            }

            CountDownLatch finished = new CountDownLatch(1);
            AtomicReference<Message> latestMessage = new AtomicReference<>();
            AtomicReference<Throwable> generationError = new AtomicReference<>();
            LiteRtAgentProtocol.ResponseAccumulator responseAccumulator =
                    new LiteRtAgentProtocol.ResponseAccumulator();
            java.util.concurrent.atomic.AtomicInteger callbackCount =
                    new java.util.concurrent.atomic.AtomicInteger();
            StringBuilder generatedText = new StringBuilder();
            try {
                if (current.getAutomaticToolCalling()) {
                    throw new IllegalStateException(
                            "LiteRT automatic tool calling must remain disabled.");
                }
                long requiredTokens = (long) current.getTokenCount()
                        + request.inputUpperBoundTokens + outputTokens
                        + AgentTokenBudgeter.SAFETY_RESERVE_TOKENS;
                if (requiredTokens > contextTokens) {
                    throw new IOException("The local Agent request exceeds the model's "
                            + "token context budget.");
                }
                Log.i(AGENT_LOG_TAG, "request-budget contextTokens=" + contextTokens
                        + " inputBudgetTokens=" + request.inputBudgetTokens
                        + " estimatedInputTokens=" + request.estimatedContextTokens
                        + " schemaTokens=" + request.schemaUpperBoundTokens
                        + " systemTokens=" + request.systemUpperBoundTokens
                        + " historyTokens=" + request.historyUpperBoundTokens
                        + " tools=" + request.toolNames);
                Log.i(AGENT_LOG_TAG, "generation-start round=" + responseRound
                        + " requireToolCall=" + requireToolCall
                        + " automaticToolCalling=" + current.getAutomaticToolCalling()
                        + " outputTokenLimit=" + outputTokens
                        + " toolCount=" + request.config.getTools().size());
                current.sendMessageStream(request.input, new MessageCallback() {
                    @Override
                    public void onMessage(Message message) {
                        latestMessage.set(message);
                        responseAccumulator.accept(message);
                        int count = callbackCount.incrementAndGet();
                        if (count == 1 || (message != null
                                && (message.getFinishReason() != null
                                || (message.getToolCalls() != null
                                && !message.getToolCalls().isEmpty())))) {
                            Log.i(AGENT_LOG_TAG, "stream-message callback=" + count + " "
                                    + responseDiagnostics(message));
                        }
                        String visible = LiteRtAgentProtocol.visibleText(message);
                        if (!visible.isEmpty()) {
                            synchronized (generatedText) {
                                generatedText.append(visible);
                            }
                            textListener.onText(visible);
                        }
                    }

                    @Override
                    public void onDone() {
                        Log.i(AGENT_LOG_TAG, "stream-done callbacks=" + callbackCount.get()
                                + " " + responseDiagnostics(latestMessage.get()));
                        finished.countDown();
                    }

                    @Override
                    public void onError(Throwable error) {
                        generationError.compareAndSet(null, error);
                        Log.e(AGENT_LOG_TAG, "stream-error type=" + errorType(error));
                        finished.countDown();
                    }
                }, Collections.emptyMap(), null, null, null, outputTokens, null, null,
                        LiteRtAgentProtocol.toolChoice(request));
                if (!finished.await(10, TimeUnit.MINUTES)) {
                    current.cancelProcess();
                    throw new IOException("LiteRT-LM Agent inference timed out.");
                }
                Throwable error = generationError.get();
                if (error != null) {
                    if (error instanceof Exception) throw (Exception) error;
                    throw new IOException("LiteRT-LM Agent inference failed.", error);
                }
                if (current.getTokenCount() > contextTokens) {
                    throw new IOException("LiteRT-LM exhausted the model context during "
                            + "Agent generation.");
                }
                String text;
                synchronized (generatedText) {
                    text = generatedText.toString();
                }
                try {
                    Message assembledMessage = responseAccumulator.finish();
                    Log.i(AGENT_LOG_TAG, "assembled-response "
                            + responseDiagnostics(assembledMessage));
                    AgentModelProvider.Response response = LiteRtAgentProtocol.parseResponse(
                            assembledMessage, text, conversationId, responseRound);
                    Log.i(AGENT_LOG_TAG, "parsed-response round=" + responseRound
                            + " visibleTextChars=" + response.text.length()
                            + " toolCallCount=" + response.toolCalls.size());
                    return response;
                } catch (Exception exception) {
                    Log.e(AGENT_LOG_TAG, "response-parse-error type="
                            + errorType(exception));
                    throw exception;
                }
            } catch (InterruptedException exception) {
                current.cancelProcess();
                Thread.currentThread().interrupt();
                throw exception;
            } catch (Exception exception) {
                Log.e(AGENT_LOG_TAG, "generation-failed type=" + errorType(exception));
                throw exception;
            } finally {
                synchronized (this) {
                    if (agentConversation == current) agentConversation = null;
                }
                closeConversation(current);
            }
        }

        private static String responseDiagnostics(Message message) {
            if (message == null) return "response=null";
            StringBuilder summary = new StringBuilder("responseType=")
                    .append(message.getClass().getSimpleName())
                    .append(" role=").append(safeDiagnosticLabel(String.valueOf(message.getRole())))
                    .append(" finishReason=")
                    .append(safeDiagnosticLabel(message.getFinishReason()));

            Map<String, String> channels = message.getChannels();
            summary.append(" channelNames=");
            if (channels == null || channels.isEmpty()) {
                summary.append("[]");
            } else {
                summary.append('[');
                boolean first = true;
                for (String channel : channels.keySet()) {
                    if (!first) summary.append(',');
                    summary.append(safeDiagnosticLabel(channel));
                    first = false;
                }
                summary.append(']');
            }

            List<Content> segments = message.getContents() == null
                    ? null : message.getContents().getContents();
            summary.append(" segmentTypes=");
            if (segments == null || segments.isEmpty()) {
                summary.append("[]");
            } else {
                summary.append('[');
                int textChars = 0;
                for (int index = 0; index < segments.size(); index++) {
                    if (index > 0) summary.append(',');
                    Content segment = segments.get(index);
                    summary.append(segment == null ? "null"
                            : segment.getClass().getSimpleName());
                    if (segment instanceof Content.Text) {
                        String text = ((Content.Text) segment).getText();
                        textChars += text == null ? 0 : text.length();
                    }
                }
                summary.append("] textChars=").append(textChars);
            }

            List<ToolCall> calls = message.getToolCalls();
            summary.append(" toolCalls=");
            if (calls == null || calls.isEmpty()) {
                summary.append("[]");
            } else {
                summary.append('[');
                for (int index = 0; index < calls.size(); index++) {
                    if (index > 0) summary.append(',');
                    ToolCall call = calls.get(index);
                    summary.append(call == null ? "null"
                            : safeDiagnosticLabel(call.getName()) + "(argKeyCount="
                            + (call.getArguments() == null ? 0 : call.getArguments().size())
                            + argumentDiagnostics(call) + ')');
                }
                summary.append(']');
            }
            return summary.toString();
        }

        private static String argumentDiagnostics(ToolCall call) {
            Map<String, Object> arguments = call == null ? null : call.getArguments();
            if (arguments == null || arguments.isEmpty()) return "";
            StringBuilder summary = new StringBuilder(" argKeys=");
            boolean first = true;
            for (String key : arguments.keySet()) {
                if (!first) summary.append(',');
                summary.append(safeDiagnosticLabel(key));
                first = false;
            }
            for (String key : new String[]{"path", "target", "replacement"}) {
                Object value = arguments.get(key);
                if (value instanceof String) {
                    summary.append(' ').append(key).append("Chars=")
                            .append(((String) value).length());
                }
            }
            return summary.toString();
        }

        private static String safeDiagnosticLabel(String value) {
            if (value == null) return "null";
            return value.matches("[A-Za-z0-9_.-]{1,48}") ? value : "other";
        }

        private static String errorType(Throwable error) {
            return error == null ? "null" : error.getClass().getName();
        }

        @Override
        public synchronized void prepare(int maxOutputTokens) {
            if (closed) throw new IllegalStateException("The model engine is closed.");
            if (maxOutputTokens <= 0) {
                throw new IllegalArgumentException("A positive output token limit is required.");
            }
            if (conversation == null) {
                conversation = engine.createConversation(
                        conversationConfig(maxOutputTokens));
            }
        }

        @Override
        public void cancel() {
            Conversation current;
            Conversation currentAgent;
            synchronized (this) {
                current = closed ? null : conversation;
                currentAgent = closed ? null : agentConversation;
            }
            if (current != null) current.cancelProcess();
            if (currentAgent != null) currentAgent.cancelProcess();
        }

        @Override
        public void close() {
            Conversation current;
            Conversation currentAgent;
            synchronized (this) {
                if (closed) return;
                closed = true;
                current = conversation;
                conversation = null;
                currentAgent = agentConversation;
                agentConversation = null;
            }
            RuntimeException closeFailure = null;
            try {
                if (current != null && current.isAlive()) current.close();
            } catch (RuntimeException exception) {
                closeFailure = exception;
            }
            try {
                if (currentAgent != null && currentAgent.isAlive()) currentAgent.close();
            } catch (RuntimeException exception) {
                if (closeFailure == null) closeFailure = exception;
                else closeFailure.addSuppressed(exception);
            }
            try {
                if (engine.isInitialized()) engine.close();
            } catch (RuntimeException exception) {
                if (closeFailure == null) closeFailure = exception;
                else closeFailure.addSuppressed(exception);
            }
            if (closeFailure != null) throw closeFailure;
        }

        private void closeConversation(Conversation target) {
            if (target != null && target.isAlive()) target.close();
        }

        private void closeConversation(Conversation target, Throwable error,
                                      LocalAIProvider.EngineListener listener) {
            Throwable result = error;
            synchronized (this) {
                if (conversation == target) conversation = null;
            }
            try {
                if (target.isAlive()) target.close();
            } catch (RuntimeException closeError) {
                if (result == null) result = closeError;
                else result.addSuppressed(closeError);
            }
            if (result == null) listener.onComplete();
            else listener.onError(result);
        }
    }

    static ConversationConfig conversationConfig(int maxOutputTokens) {
        if (maxOutputTokens <= 0) {
            throw new IllegalArgumentException("A positive output token limit is required.");
        }
        return new ConversationConfig(null, Collections.emptyList(), Collections.emptyList(),
                null, false, Collections.emptyList(), Collections.emptyMap(), null, false,
                maxOutputTokens);
    }
}
