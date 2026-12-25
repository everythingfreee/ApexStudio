package com.shaheer.apexstudio.utils.ai.litert;

import com.google.ai.edge.litertlm.Content;
import com.google.ai.edge.litertlm.Contents;
import com.google.ai.edge.litertlm.Message;
import com.google.ai.edge.litertlm.Role;
import com.google.ai.edge.litertlm.ToolCall;
import com.google.ai.edge.litertlm.ToolChoice;
import com.shaheer.apexstudio.utils.ai.AgentModelProvider;

import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class LiteRtAgentProtocolTest {

    @Test
    public void assignsStableDistinctIdsToMultipleCalls() throws Exception {
        Map<String, Object> firstArguments = new HashMap<>();
        firstArguments.put("path", "app/src/Main.java");
        Map<String, Object> secondArguments = new HashMap<>();
        secondArguments.put("path", "app/src/Other.java");
        Message message = new Message(Role.MODEL, Contents.Companion.of(""),
                Arrays.asList(new ToolCall("read_file", firstArguments),
                        new ToolCall("read_file", secondArguments)),
                Collections.emptyMap(), null, null);

        AgentModelProvider.Response response = LiteRtAgentProtocol.parseResponse(message, "",
                "conversation-1", 3);
        AgentModelProvider.Response repeated = LiteRtAgentProtocol.parseResponse(message, "",
                "conversation-1", 3);

        assertEquals(2, response.toolCalls.size());
        assertNotEquals(response.toolCalls.get(0).id, response.toolCalls.get(1).id);
        assertEquals(response.toolCalls.get(0).id, repeated.toolCalls.get(0).id);
        assertEquals(response.toolCalls.get(1).id, repeated.toolCalls.get(1).id);
    }

    @Test
    public void ordinaryAssistantTextDoesNotBecomeAToolCall() throws Exception {
        Message message = new Message(Role.MODEL, Contents.Companion.of(
                new Content.Text("The project contains two modules.")),
                Collections.emptyList(), Collections.emptyMap(), null, null);

        AgentModelProvider.Response response = LiteRtAgentProtocol.parseResponse(message,
                "The project contains two modules.", "conversation-2", 1);

        assertEquals("The project contains two modules.", response.text);
        assertTrue(response.toolCalls.isEmpty());
    }

    @Test
    public void preservesToolCallsWhenTerminalStreamEventIsEmpty() throws Exception {
        ToolCall call = new ToolCall("get_app_info", Collections.emptyMap());
        LiteRtAgentProtocol.ResponseAccumulator accumulator =
                new LiteRtAgentProtocol.ResponseAccumulator();
        accumulator.accept(new Message(Role.MODEL, Contents.Companion.of(""),
                Collections.singletonList(call), Collections.emptyMap(), null, null));
        accumulator.accept(new Message(Role.MODEL, Contents.Companion.of(""),
                Collections.emptyList(), Collections.emptyMap(), "stop", null));

        Message assembled = accumulator.finish();
        AgentModelProvider.Response response = LiteRtAgentProtocol.parseResponse(assembled, "",
                "conversation-stream", 1);

        assertEquals("stop", assembled.getFinishReason());
        assertEquals(1, response.toolCalls.size());
        assertEquals("get_app_info", response.toolCalls.get(0).name);
        assertEquals(0, response.toolCalls.get(0).arguments.length());
    }

    @Test
    public void rejectsEmptyAndMalformedNativeResponses() {
        Message empty = new Message(Role.MODEL, Contents.Companion.of(""),
                Collections.emptyList(), Collections.emptyMap(), "stop", null);
        assertThrows(IOException.class, () -> LiteRtAgentProtocol.parseResponse(empty, "",
                "conversation-empty", 1));

        Message malformed = new Message(Role.MODEL, Contents.Companion.of(""),
                Collections.singletonList(new ToolCall("", Collections.emptyMap())),
                Collections.emptyMap(), "stop", null);
        assertThrows(IOException.class, () -> LiteRtAgentProtocol.parseResponse(malformed, "",
                "conversation-malformed", 1));
    }

    @Test
    public void privateReasoningChannelsAreNotRenderedAsAssistantText() {
        Message message = new Message(Role.MODEL, Contents.Companion.of(
                new Content.Text("private thought")), Collections.emptyList(),
                Collections.singletonMap("analysis", "private"), null, null);

        assertEquals("", LiteRtAgentProtocol.visibleText(message));
    }

    @Test
    public void createsManualToolCallingRequestsAndRejectsMismatchedResults()
            throws Exception {
        List<JSONObject> tools = Collections.singletonList(toolDefinition());
        List<JSONObject> validHistory = Arrays.asList(
                new JSONObject().put("role", "system").put("content", "instructions"),
                new JSONObject().put("role", "user").put("content", "inspect the project"),
                new JSONObject().put("role", "assistant").put("content", "")
                        .put("tool_calls", new org.json.JSONArray().put(toolCall("call-1"))),
                new JSONObject().put("role", "tool").put("tool_call_id", "call-1")
                        .put("name", "read_file").put("content", "{\"status\":\"ok\"}"),
                new JSONObject().put("role", "user").put("content", "summarize the result"));

        LiteRtAgentProtocol.Request request = LiteRtAgentProtocol.createRequest(validHistory,
                tools, 4096, 512, "conversation-3", 2, true);

        assertFalse(request.config.getAutomaticToolCalling());
        assertTrue(LiteRtAgentProtocol.toolChoice(request) instanceof ToolChoice.Required);

        List<JSONObject> mismatchedHistory = Arrays.asList(
                validHistory.get(0), validHistory.get(1), validHistory.get(2),
                new JSONObject().put("role", "tool").put("tool_call_id", "unknown")
                        .put("name", "read_file").put("content", "{\"status\":\"ok\"}"),
                validHistory.get(4));
        assertThrows(IllegalArgumentException.class,
                () -> LiteRtAgentProtocol.createRequest(mismatchedHistory, tools, 4096, 512,
                        "conversation-3", 2, false));
    }

    @Test
    public void finalAnswerRequestCanDisableToolsAfterEvidenceIsCollected() throws Exception {
        List<JSONObject> messages = Arrays.asList(
                new JSONObject().put("role", "system").put("content", "instructions"),
                new JSONObject().put("role", "user").put("content", "explain the evidence"));

        LiteRtAgentProtocol.Request request = LiteRtAgentProtocol.createRequest(messages,
                Collections.emptyList(), 4096, 512, "final-answer", 3, false);

        assertTrue(request.config.getTools().isEmpty());
        assertTrue(LiteRtAgentProtocol.toolChoice(request) instanceof ToolChoice.None);
    }

    @Test
    public void preservesTwoSequentialToolCallsAndTheirMatchingResults() throws Exception {
        List<JSONObject> tools = Arrays.asList(toolDefinition("get_app_info"),
                toolDefinition("inspect_project"));
        List<JSONObject> history = Arrays.asList(
                new JSONObject().put("role", "system").put("content", "instructions"),
                new JSONObject().put("role", "user").put("content", "run sequential tools"),
                new JSONObject().put("role", "assistant").put("content", "")
                        .put("tool_calls", new org.json.JSONArray()
                                .put(toolCall("get_app_info", "call-app"))),
                new JSONObject().put("role", "tool").put("tool_call_id", "call-app")
                        .put("name", "get_app_info")
                        .put("content", "{\"status\":\"ok\",\"result\":\"APEX_APP_INFO_OK\"}"),
                new JSONObject().put("role", "assistant").put("content", "")
                        .put("tool_calls", new org.json.JSONArray()
                                .put(toolCall("inspect_project", "call-project"))),
                new JSONObject().put("role", "tool").put("tool_call_id", "call-project")
                        .put("name", "inspect_project")
                        .put("content", "{\"status\":\"ok\",\"files\":[\"agent_probe.txt\"]}"));

        LiteRtAgentProtocol.Request request = LiteRtAgentProtocol.createRequest(history, tools,
                4096, 512, "sequential-conversation", 3, false);

        assertFalse(request.config.getAutomaticToolCalling());
        assertEquals(4, request.config.getInitialMessages().size());
    }

    private JSONObject toolDefinition() throws Exception {
        return toolDefinition("read_file");
    }

    private JSONObject toolDefinition(String name) throws Exception {
        return new JSONObject().put("name", name)
                .put("description", "Read one file")
                .put("parameters", new JSONObject().put("type", "object")
                        .put("properties", new JSONObject()));
    }

    private JSONObject toolCall(String id) throws Exception {
        return toolCall("read_file", id);
    }

    private JSONObject toolCall(String name, String id) throws Exception {
        return new JSONObject().put("id", id).put("type", "function")
                .put("function", new JSONObject().put("name", name)
                        .put("arguments", new JSONObject()));
    }
}
