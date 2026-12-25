package com.shaheer.apexstudio.utils.ai.litert;

import com.google.ai.edge.litertlm.Content;
import com.google.ai.edge.litertlm.Contents;
import com.google.ai.edge.litertlm.ConversationConfig;
import com.google.ai.edge.litertlm.Message;
import com.google.ai.edge.litertlm.OpenApiTool;
import com.google.ai.edge.litertlm.Role;
import com.google.ai.edge.litertlm.ToolCall;
import com.google.ai.edge.litertlm.ToolChoice;
import com.google.ai.edge.litertlm.ToolKt;
import com.google.ai.edge.litertlm.ToolProvider;
import com.shaheer.apexstudio.utils.ai.AgentTokenBudgeter;
import com.shaheer.apexstudio.utils.ai.AgentModelProvider;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class LiteRtAgentProtocol {

    public static final class Request {
        public final ConversationConfig config;
        public final Message input;
        public final int inputUpperBoundTokens;
        public final int estimatedContextTokens;
        public final int inputBudgetTokens;
        public final int schemaUpperBoundTokens;
        public final int systemUpperBoundTokens;
        public final int historyUpperBoundTokens;
        public final List<String> toolNames;
        public final int omittedMessages;
        public final boolean requireToolCall;

        Request(ConversationConfig config, Message input, int inputUpperBoundTokens,
                int estimatedContextTokens, int inputBudgetTokens,
                int schemaUpperBoundTokens, int systemUpperBoundTokens,
                int historyUpperBoundTokens, List<String> toolNames, int omittedMessages,
                boolean requireToolCall) {
            this.config = config;
            this.input = input;
            this.inputUpperBoundTokens = inputUpperBoundTokens;
            this.estimatedContextTokens = estimatedContextTokens;
            this.inputBudgetTokens = inputBudgetTokens;
            this.schemaUpperBoundTokens = schemaUpperBoundTokens;
            this.systemUpperBoundTokens = systemUpperBoundTokens;
            this.historyUpperBoundTokens = historyUpperBoundTokens;
            this.toolNames = Collections.unmodifiableList(new ArrayList<>(toolNames));
            this.omittedMessages = omittedMessages;
            this.requireToolCall = requireToolCall;
        }
    }

    public static final class ResponseAccumulator {
        private Message terminalMessage;
        private List<ToolCall> latestToolCalls = Collections.emptyList();

        public synchronized void accept(Message message) {
            if (message == null) return;
            terminalMessage = message;
            List<ToolCall> calls = message.getToolCalls();
            if (calls != null && !calls.isEmpty()) {
                latestToolCalls = new ArrayList<>(calls);
            }
        }

        public synchronized Message finish() {
            if (terminalMessage == null) return null;
            List<ToolCall> terminalCalls = terminalMessage.getToolCalls();
            if ((terminalCalls != null && !terminalCalls.isEmpty())
                    || latestToolCalls.isEmpty()) {
                return terminalMessage;
            }
            return new Message(terminalMessage.getRole(), terminalMessage.getContents(),
                    latestToolCalls, terminalMessage.getChannels(),
                    terminalMessage.getFinishReason(), terminalMessage.getExecutorStats());
        }
    }

    private LiteRtAgentProtocol() {}

    public static Request createRequest(List<JSONObject> messages, List<JSONObject> definitions,
                                        int contextTokens, int outputTokens,
                                        String conversationId, int responseRound,
                                        boolean requireToolCall)
            throws Exception {
        AgentTokenBudgeter.Result budget = AgentTokenBudgeter.fit(
                messages, definitions, contextTokens);
        List<JSONObject> history = budget.messages;
        if (outputTokens <= 0 || outputTokens > AgentTokenBudgeter.OUTPUT_RESERVE_TOKENS) {
            throw new IllegalArgumentException("The local Agent output budget is invalid.");
        }
        int last = history.size() - 1;
        while (last >= 0 && "system".equals(history.get(last).optString("role"))) last--;
        if (last < 0) throw new IllegalArgumentException("The local Agent request has no input.");

        int inputStart = last;
        String inputRole = history.get(last).optString("role");
        if ("tool".equals(inputRole)) {
            while (inputStart > 0
                    && "tool".equals(history.get(inputStart - 1).optString("role"))) {
                inputStart--;
            }
        } else if (!"user".equals(inputRole)) {
            throw new IllegalArgumentException(
                    "The local Agent request must end with a user message or tool result.");
        }

        List<JSONObject> initial = new ArrayList<>(history.subList(0, inputStart));
        String systemText = joinSystemMessages(initial);
        Map<String, String> pendingCalls = new LinkedHashMap<>();
        List<Message> initialMessages = convertInitialMessages(initial, pendingCalls);
        Message input = convertInputMessages(history.subList(inputStart, history.size()),
                pendingCalls);
        List<ToolProvider> providers = makeToolProviders(definitions);
        long inputUpperBound = 64;
        for (int index = inputStart; index < history.size(); index++) {
            inputUpperBound += AgentTokenBudgeter.upperBoundTokens(history.get(index));
        }
        if (inputUpperBound > Integer.MAX_VALUE) {
            throw new IOException("The current local Agent input is too large.");
        }
        ConversationConfig config = new ConversationConfig(
                systemText.isEmpty() ? null : Contents.Companion.of(systemText),
                initialMessages, providers, null, false, Collections.emptyList(),
                Collections.emptyMap(), null, false, outputTokens, null, false,
                null, null, null);
        if (config.getAutomaticToolCalling()) {
            throw new IllegalStateException("Local Agent requires manual tool calling.");
        }
        List<String> toolNames = new ArrayList<>();
        for (JSONObject definition : definitions) {
            toolNames.add(definition.optString("name"));
        }
        return new Request(config, input, (int) inputUpperBound,
                budget.inputUpperBoundTokens, budget.inputBudgetTokens,
                budget.schemaUpperBoundTokens, budget.systemUpperBoundTokens,
                budget.historyUpperBoundTokens, toolNames, budget.omittedMessages,
                requireToolCall);
    }

    public static AgentModelProvider.Response parseResponse(Message message,
                                                            String accumulatedText,
                                                            String conversationId,
                                                            int responseRound)
            throws Exception {
        if (message == null) throw new IOException("LiteRT-LM returned no final message.");
        List<AgentModelProvider.ToolCall> calls = new ArrayList<>();
        List<ToolCall> nativeCalls = message.getToolCalls();
        if (nativeCalls != null) {
            for (int index = 0; index < nativeCalls.size(); index++) {
                ToolCall nativeCall = nativeCalls.get(index);
                if (nativeCall == null || nativeCall.getName() == null
                        || nativeCall.getName().trim().isEmpty()
                        || nativeCall.getArguments() == null) {
                    throw new IOException("LiteRT-LM returned a malformed structured tool call.");
                }
                JSONObject arguments;
                try {
                    arguments = new JSONObject(nativeCall.getArguments());
                } catch (RuntimeException exception) {
                    throw new IOException("LiteRT-LM returned invalid arguments for "
                            + nativeCall.getName() + ".", exception);
                }
                String id = stableCallId(conversationId, responseRound, index,
                        nativeCall.getName(), arguments);
                calls.add(new AgentModelProvider.ToolCall(id, nativeCall.getName(), arguments));
            }
        }
        String text = accumulatedText == null ? "" : accumulatedText;
        if (text.trim().isEmpty() && calls.isEmpty()) {
            throw new IOException("LiteRT-LM returned neither assistant text nor tool calls.");
        }
        return new AgentModelProvider.Response(text, calls);
    }

    public static String visibleText(Message message) {
        if (message == null || hasPrivateChannel(message.getChannels())) return "";
        StringBuilder text = new StringBuilder();
        List<Content> contents = message.getContents().getContents();
        if (contents == null) return "";
        for (Content content : contents) {
            if (content instanceof Content.Text) text.append(((Content.Text) content).getText());
        }
        return text.toString();
    }

    public static ToolChoice toolChoice(Request request) {
        if (request.requireToolCall) return ToolChoice.Required.INSTANCE;
        return request.config.getTools().isEmpty()
                ? ToolChoice.None.INSTANCE : ToolChoice.Auto.INSTANCE;
    }

    public static String stableCallId(String conversationId, int responseRound,
                                      int index, String name, JSONObject arguments) {
        String seed = String.valueOf(conversationId) + ':' + responseRound + ':' + index + ':'
                + name + ':' + canonical(arguments);
        UUID value = UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8));
        return "local-" + value;
    }

    private static String joinSystemMessages(List<JSONObject> messages) {
        StringBuilder result = new StringBuilder();
        for (JSONObject message : messages) {
            if (!"system".equals(message.optString("role"))) continue;
            String content = message.optString("content");
            if (content.isEmpty()) continue;
            if (result.length() > 0) result.append("\n\n");
            result.append(content);
        }
        return result.toString();
    }

    private static List<Message> convertInitialMessages(List<JSONObject> messages,
                                                        Map<String, String> pendingCalls)
            throws Exception {
        List<Message> converted = new ArrayList<>();
        for (JSONObject message : messages) {
            String role = message.optString("role");
            if ("system".equals(role)) continue;
            if ("tool".equals(role)) {
                converted.add(convertToolMessages(Collections.singletonList(message), pendingCalls));
            } else {
                converted.add(convertConversationMessage(message, pendingCalls));
            }
        }
        return converted;
    }

    private static Message convertInputMessages(List<JSONObject> inputs,
                                                Map<String, String> pendingCalls)
            throws Exception {
        if (inputs.isEmpty()) throw new IOException("The local Agent request input is empty.");
        String role = inputs.get(0).optString("role");
        for (JSONObject input : inputs) {
            if (!role.equals(input.optString("role"))) {
                throw new IOException("Mixed roles cannot be sent as one local Agent input.");
            }
        }
        if ("user".equals(role)) {
            if (!pendingCalls.isEmpty()) {
                throw new IOException("The local Agent cannot continue with an unanswered tool call.");
            }
            if (inputs.size() != 1) {
                throw new IOException("A local Agent request must contain one user message.");
            }
            return message(Role.USER, Contents.Companion.of(
                    new Content.Text(inputs.get(0).optString("content"))),
                    Collections.emptyList());
        }
        if (!"tool".equals(role)) {
            throw new IOException("Unsupported local Agent input role: " + role);
        }
        Message result = convertToolMessages(inputs, pendingCalls);
        if (!pendingCalls.isEmpty()) {
            throw new IOException("The local Agent is missing a result for a generated tool call.");
        }
        return result;
    }

    private static Message convertConversationMessage(JSONObject message,
                                                     Map<String, String> pendingCalls)
            throws Exception {
        String role = message.optString("role");
        if ("user".equals(role)) {
            return message(Role.USER,
                    Contents.Companion.of(new Content.Text(message.optString("content"))),
                    Collections.emptyList());
        }
        if (!"assistant".equals(role)) {
            throw new IOException("Unsupported local Agent history role: " + role);
        }

        List<Content> contents = new ArrayList<>();
        String text = message.optString("content");
        if (!text.isEmpty()) contents.add(new Content.Text(text));
        List<ToolCall> calls = new ArrayList<>();
        JSONArray nativeCalls = message.optJSONArray("tool_calls");
        if (nativeCalls != null) {
            for (int index = 0; index < nativeCalls.length(); index++) {
                JSONObject call = nativeCalls.optJSONObject(index);
                JSONObject function = call == null ? null : call.optJSONObject("function");
                String id = call == null ? "" : call.optString("id", "");
                String name = function == null ? "" : function.optString("name", "");
                if (id.trim().isEmpty() || name.trim().isEmpty()) {
                    throw new IOException("Saved Agent history contains an invalid tool call.");
                }
                JSONObject arguments = parseArguments(function.opt("arguments"), name);
                if (pendingCalls.put(id, name) != null) {
                    throw new IOException("Saved Agent history contains a duplicate tool-call ID.");
                }
                calls.add(new ToolCall(name, toJavaMap(arguments)));
            }
        }
        if (contents.isEmpty() && calls.isEmpty()) {
            throw new IOException("Saved Agent history contains an empty assistant turn.");
        }
        return message(Role.MODEL, contents(contents), calls);
    }

    private static Message convertToolMessages(List<JSONObject> messages,
                                               Map<String, String> pendingCalls)
            throws Exception {
        List<Content> results = new ArrayList<>();
        for (JSONObject message : messages) {
            String id = message.optString("tool_call_id");
            String name = message.optString("name");
            String expectedName = pendingCalls.remove(id);
            if (id.trim().isEmpty() || expectedName == null || !expectedName.equals(name)) {
                throw new IOException("A local Agent tool result does not match its originating call.");
            }
            Object response = toJavaValue(new JSONObject(message.getString("content")));
            results.add(new Content.ToolResponse(name, response));
        }
        return message(Role.TOOL, contents(results), Collections.emptyList());
    }

    private static List<ToolProvider> makeToolProviders(List<JSONObject> definitions)
            throws Exception {
        List<ToolProvider> providers = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (JSONObject definition : definitions) {
            String name = definition.optString("name", "");
            JSONObject parameters = definition.optJSONObject("parameters");
            if (!name.matches("[A-Za-z0-9_-]{1,64}") || parameters == null
                    || !names.add(name)) {
                throw new IOException("The Agent supplied an invalid or duplicate tool schema.");
            }
            JSONObject schema = new JSONObject(definition.toString());
            providers.add(ToolKt.tool(new OpenApiTool() {
                @Override
                public String getToolDescriptionJsonString() {
                    return schema.toString();
                }

                @Override
                public String execute(String arguments) {
                    throw new UnsupportedOperationException(
                            "LiteRT automatic tool execution is disabled; APEX AgentEngine "
                                    + "must execute this operation.");
                }
            }));
        }
        return providers;
    }

    private static Message message(Role role, Contents contents, List<ToolCall> toolCalls) {
        return new Message(role, contents, toolCalls, Collections.emptyMap(), null, null);
    }

    private static Contents contents(List<Content> values) {
        return Contents.Companion.of(values);
    }

    private static JSONObject parseArguments(Object value, String name) throws IOException {
        try {
            if (value instanceof JSONObject) return new JSONObject(value.toString());
            if (value instanceof String) return new JSONObject((String) value);
            if (value instanceof Map) return new JSONObject((Map<?, ?>) value);
        } catch (JSONException | RuntimeException exception) {
            throw new IOException("Saved arguments for " + name + " are malformed.", exception);
        }
        throw new IOException("Saved arguments for " + name + " are not a JSON object.");
    }

    private static Map<String, Object> toJavaMap(JSONObject object) throws Exception {
        Map<String, Object> result = new LinkedHashMap<>();
        Iterator<String> keys = object.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            result.put(key, toJavaValue(object.get(key)));
        }
        return result;
    }

    private static Object toJavaValue(Object value) throws Exception {
        if (value instanceof JSONObject) return toJavaMap((JSONObject) value);
        if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            List<Object> result = new ArrayList<>(array.length());
            for (int index = 0; index < array.length(); index++) {
                result.add(toJavaValue(array.get(index)));
            }
            return result;
        }
        if (value == JSONObject.NULL) return null;
        return value;
    }

    private static boolean hasPrivateChannel(Map<String, String> channels) {
        if (channels == null) return false;
        for (Map.Entry<String, String> channel : channels.entrySet()) {
            String value = (channel.getKey() + " " + channel.getValue())
                    .toLowerCase(Locale.ROOT);
            if (value.contains("analysis") || value.contains("reasoning")
                    || value.contains("thought") || value.contains("private")
                    || value.contains("internal")) return true;
        }
        return false;
    }

    private static String canonical(Object value) {
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            List<String> keys = new ArrayList<>();
            Iterator<String> iterator = object.keys();
            while (iterator.hasNext()) keys.add(iterator.next());
            Collections.sort(keys);
            StringBuilder result = new StringBuilder("{");
            for (String key : keys) {
                if (result.length() > 1) result.append(',');
                result.append(JSONObject.quote(key)).append(':')
                        .append(canonical(object.opt(key)));
            }
            return result.append('}').toString();
        }
        if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            StringBuilder result = new StringBuilder("[");
            for (int index = 0; index < array.length(); index++) {
                if (index > 0) result.append(',');
                result.append(canonical(array.opt(index)));
            }
            return result.append(']').toString();
        }
        if (value == null || value == JSONObject.NULL) return "null";
        if (value instanceof String) return JSONObject.quote((String) value);
        return String.valueOf(value);
    }
}
