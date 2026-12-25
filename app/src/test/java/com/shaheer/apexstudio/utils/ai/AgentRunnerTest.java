package com.shaheer.apexstudio.utils.ai;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class AgentRunnerTest {

    @Test
    public void localReadOnlyAndEditToolSetsFitGemmaContextBudget() throws Exception {
        List<JSONObject> allTools = AgentRunner.buildToolDefinitions();
        String[] requests = {
                "Inspect the project using the available tools.",
                "Change a source file.",
                "Fix a source bug.",
                "Change an XML attribute in the manifest.",
                "Create a new file.",
                "Rollback and restore the previous file.",
                "Inspect resources and validate the project.",
                "Run the project build validation.",
                "Analyze DEX and Smali metadata."
        };
        for (String request : requests) assertFits(allTools, request);

        List<JSONObject> editTools = AgentRunner.selectLocalToolDefinitions(allTools,
                "Change a source file.");
        assertEquals("generate_patch", editTools.get(editTools.size() - 1).getString("name"));
        JSONObject patch = editTools.get(editTools.size() - 1);
        assertTrue(patch.getJSONObject("parameters").getJSONObject("properties")
                .has("target"));
        assertTrue(patch.getJSONObject("parameters").getJSONArray("required").toString()
                .contains("\"target\""));
    }

    @Test
    public void sourceEditFitsWithEditDiscoveryInstructions() throws Exception {
        List<JSONObject> tools = AgentRunner.selectLocalToolDefinitions(
                AgentRunner.buildToolDefinitions(),
                "Change the count field in src/Counter.java from 1 to 7.");
        assertFalse(containsTool(tools, "get_app_info"));
        assertFalse(containsTool(tools, "inspect_project"));
        assertFalse(containsTool(tools, "file_search"));
        assertTrue(containsTool(tools, "search_code"));
        assertTrue(containsTool(tools, "read_file"));
        assertTrue(containsTool(tools, "generate_patch"));
        JSONObject searchProperties = findTool(tools, "search_code")
                .getJSONObject("parameters").getJSONObject("properties");
        assertTrue(searchProperties.has("query"));
        assertFalse(searchProperties.has("regex"));
        assertFalse(searchProperties.has("case_sensitive"));
        assertFalse(searchProperties.has("limit"));
        List<JSONObject> discoveryTools =
                AgentRunner.selectEditToolsForRound(tools, false, false);
        assertTrue(containsTool(discoveryTools, "search_code"));
        assertTrue(containsTool(discoveryTools, "read_file"));
        assertFalse(containsTool(discoveryTools, "generate_patch"));
        List<JSONObject> proposalTools =
                AgentRunner.selectEditToolsForRound(tools, true, false);
        assertEquals(Arrays.asList("generate_patch"), names(proposalTools));
        List<JSONObject> recoveryTools =
                AgentRunner.selectEditToolsForRound(tools, true, true);
        assertTrue(containsTool(recoveryTools, "search_code"));
        assertTrue(containsTool(recoveryTools, "read_file"));
        assertTrue(containsTool(recoveryTools, "generate_patch"));

        JSONObject searchCall = new JSONObject().put("role", "assistant")
                .put("tool_calls", new org.json.JSONArray().put(new JSONObject()
                        .put("id", "search-call")
                        .put("type", "function")
                        .put("function", new JSONObject().put("name", "search_code")
                                .put("arguments", "{\"query\":\"count\"}"))));
        JSONObject searchResult = new JSONObject().put("role", "tool")
                .put("tool_call_id", "search-call").put("name", "search_code")
                .put("content", new JSONObject().put("status", "ok")
                        .put("count", 1).put("files_scanned", 1)
                        .put("truncated", false)
                        .put("results", new org.json.JSONArray().put(new JSONObject()
                                .put("path", "src/Counter.java").put("line", 3)
                                .put("snippet", "private int count = 1;")
                                .put("match_type", "Literal content"))).toString());
        JSONObject readCall = new JSONObject().put("role", "assistant")
                .put("tool_calls", new org.json.JSONArray().put(new JSONObject()
                        .put("id", "read-call")
                        .put("type", "function")
                        .put("function", new JSONObject().put("name", "read_file")
                                .put("arguments", "{\"path\":\"src/Counter.java\"}"))));
        JSONObject readResult = new JSONObject().put("role", "tool")
                .put("tool_call_id", "read-call").put("name", "read_file")
                .put("content", new JSONObject().put("status", "ok")
                        .put("path", "src/Counter.java")
                        .put("content", "package demo;\\npublic class Counter {\\n"
                                + "    private int count = 1;\\n"
                                + "    public int getCount() { return count; }\\n}").toString());
        List<JSONObject> messages = Arrays.asList(
                new JSONObject().put("role", "system")
                        .put("content", AgentRunner.SYSTEM_INSTRUCTIONS),
                new JSONObject().put("role", "system")
                        .put("content", AgentRunner.EDIT_DISCOVERY_INSTRUCTIONS),
                new JSONObject().put("role", "user")
                        .put("content", "What is the current value of count in "
                                + "src/Counter.java?"),
                new JSONObject().put("role", "assistant")
                        .put("content", "The current value is 1."),
                new JSONObject().put("role", "user")
                        .put("content", "Change the count field in src/Counter.java "
                                + "from 1 to 7."),
                searchCall, searchResult, readCall, readResult);

        AgentTokenBudgeter.Result result =
                AgentTokenBudgeter.fit(messages, proposalTools, 4096);

        assertTrue(result.inputUpperBoundTokens < result.inputBudgetTokens);
        assertTrue(result.messages.toString().contains("src/Counter.java"));
    }

    @Test
    public void explicitReadOnlyRequestDoesNotEnableEditTools() throws Exception {
        List<JSONObject> tools = AgentRunner.selectLocalToolDefinitions(
                AgentRunner.buildToolDefinitions(),
                "Read src/Counter.java and report the current count. Do not edit.");

        assertFalse(containsTool(tools, "generate_patch"));
        assertFalse(containsTool(tools, "apply_patch"));
        assertFalse(containsTool(tools, "set_xml_attribute"));
    }

    @Test
    public void editProposalIsRequiredOnlyAfterReadingTargetAndBeforeHandlingProposal() {
        assertFalse(AgentRunner.requiresEditProposalTool(true, false, false, false));
        assertTrue(AgentRunner.requiresEditProposalTool(true, true, false, false));
        assertFalse(AgentRunner.requiresEditProposalTool(true, true, true, false));
        assertFalse(AgentRunner.requiresEditProposalTool(true, true, false, true));
        assertFalse(AgentRunner.requiresEditProposalTool(false, true, false, false));
    }

    @Test
    public void broadProjectQuestionsReceiveOnlyReadOnlyExplorationTools() throws Exception {
        List<JSONObject> allTools = AgentRunner.buildToolDefinitions();
        String[] prompts = {
                "Explain this project.",
                "Find the main application entry point and explain how the app starts.",
                "Explain how the main screens communicate with the data layer.",
                "Find the dependencies and explain what they are used for."
        };
        for (String prompt : prompts) {
            assertTrue(AgentRunner.isProjectExplorationRequest(prompt));
            List<JSONObject> tools = AgentRunner.selectLocalToolDefinitions(allTools, prompt);
            assertToolPresent(tools, "inspect_project");
            assertToolPresent(tools, "file_search");
            assertToolPresent(tools, "search_code");
            assertToolPresent(tools, "read_file");
            assertToolPresent(tools, "inspect_manifest");
            assertToolPresent(tools, "inspect_resources");
            assertToolPresent(tools, "analyze_dex");
            assertFalse(containsTool(tools, "generate_patch"));
            assertFalse(containsTool(tools, "create_file"));
            assertFalse(containsTool(tools, "set_xml_attribute"));
        }

        assertFalse(AgentRunner.isProjectExplorationRequest("Fix the project startup crash."));
        List<JSONObject> editTools = AgentRunner.selectLocalToolDefinitions(allTools,
                "Fix the project startup crash.");
        assertTrue(containsTool(editTools, "generate_patch"));
    }

    @Test
    public void firstProjectInspectionFitsWithProjectInstructionsAndRequiredToolSchema()
            throws Exception {
        List<JSONObject> allTools = AgentRunner.buildToolDefinitions();
        List<JSONObject> tools = AgentRunner.selectLocalToolDefinitions(allTools,
                "Explain this project.");
        List<JSONObject> firstRoundTools = new java.util.ArrayList<>();
        for (JSONObject tool : tools) {
            if ("inspect_project".equals(tool.optString("name"))) firstRoundTools.add(tool);
        }
        List<JSONObject> messages = Arrays.asList(
                new JSONObject().put("role", "system")
                        .put("content", AgentRunner.SYSTEM_INSTRUCTIONS),
                new JSONObject().put("role", "system")
                        .put("content", AgentRunner.PROJECT_EXPLORATION_INSTRUCTIONS),
                new JSONObject().put("role", "user").put("content", "Explain this project."));

        AgentTokenBudgeter.Result result =
                AgentTokenBudgeter.fit(messages, firstRoundTools, 4096);

        assertTrue(result.inputUpperBoundTokens < result.inputBudgetTokens);
        assertEquals(1, firstRoundTools.size());
    }

    @Test
    public void followUpTurnDropsStaleDiscoveryInstructionsBeforeContextBudgeting()
            throws Exception {
        String priorFinding = "Earlier project finding: " + repeat('x', 350)
                + " src/Counter.java";
        List<JSONObject> messages = new ArrayList<>(Arrays.asList(
                new JSONObject().put("role", "system")
                        .put("content", AgentRunner.SYSTEM_INSTRUCTIONS),
                new JSONObject().put("role", "system")
                        .put("content", AgentRunner.PROJECT_EXPLORATION_INSTRUCTIONS),
                new JSONObject().put("role", "user")
                        .put("content", "Explain the project architecture and list its files."),
                new JSONObject().put("role", "assistant").put("content", priorFinding),
                new JSONObject().put("role", "user")
                        .put("content", "Which file did the earlier inspection identify? "
                                + repeat('y', 180))));
        List<JSONObject> tools = AgentRunner.selectLocalToolDefinitions(
                AgentRunner.buildToolDefinitions(),
                "Which file did the earlier inspection identify?");

        assertThrows(IllegalArgumentException.class,
                () -> AgentTokenBudgeter.fit(messages, tools, 4096));

        AgentRunner.removeTurnScopedInstructions(messages);
        AgentTokenBudgeter.Result result = AgentTokenBudgeter.fit(messages, tools, 4096);

        assertTrue(result.messages.stream()
                .anyMatch(message -> message.optString("content").contains(priorFinding)));
        assertFalse(result.messages.stream().anyMatch(message ->
                AgentRunner.PROJECT_EXPLORATION_INSTRUCTIONS.equals(
                        message.optString("content"))));
    }

    @Test
    public void projectToolSchemasAreNarrowedAfterWorkspaceTypeIsKnown() throws Exception {
        List<JSONObject> candidates = AgentRunner.selectLocalToolDefinitions(
                AgentRunner.buildToolDefinitions(), "Explain this project.");
        List<JSONObject> firstRound = AgentRunner.selectProjectToolsForRound(candidates, 1,
                "", "Explain this project.", java.util.Collections.emptySet());
        List<JSONObject> apkRound = AgentRunner.selectProjectToolsForRound(candidates, 2,
                "Extracted Android APK", "Explain this project.",
                java.util.Collections.emptySet());
        List<JSONObject> sourceRound = AgentRunner.selectProjectToolsForRound(candidates, 2,
                "Android project or APK source", "Explain this project.",
                java.util.Collections.emptySet());
        List<JSONObject> screenRound = AgentRunner.selectProjectToolsForRound(candidates, 2,
                "Extracted Android APK", "Explain the main screens and data layer.",
                java.util.Collections.emptySet());
        List<JSONObject> dependencyRound = AgentRunner.selectProjectToolsForRound(candidates, 2,
                "Extracted Android APK", "Find dependencies.",
                java.util.Collections.emptySet());

        assertEquals(java.util.Collections.singletonList("inspect_project"), names(firstRound));
        assertEquals(java.util.Collections.singletonList("inspect_manifest"), names(apkRound));
        assertEquals(java.util.Collections.singletonList("file_search"), names(sourceRound));
        assertEquals(java.util.Collections.singletonList("analyze_dex"), names(screenRound));
        assertEquals(java.util.Collections.singletonList("analyze_dex"), names(dependencyRound));
        List<JSONObject> sourceSearchRound = AgentRunner.selectProjectToolsForRound(candidates, 3,
                "Android project or APK source", "Explain this project.",
                new java.util.HashSet<>(java.util.Collections.singletonList("file_search")));
        assertEquals(java.util.Collections.singletonList("search_code"),
                names(sourceSearchRound));
        assertFalse(containsTool(apkRound, "generate_patch"));
        assertFalse(containsTool(sourceRound, "create_file"));
    }

    @Test
    public void projectExplorationRequiresEvidenceBeforeAcceptingFinalResponse() {
        assertTrue(AgentRunner.requiresProjectEvidenceTool(true, false));
        assertFalse(AgentRunner.requiresProjectEvidenceTool(true, true));
        assertFalse(AgentRunner.requiresProjectEvidenceTool(false, false));
    }

    @Test
    public void capabilityVerificationRequiresBothSequentialToolCalls() {
        assertTrue(AgentRunner.requiresSequentialToolCall(2, 0));
        assertTrue(AgentRunner.requiresSequentialToolCall(2, 1));
        assertFalse(AgentRunner.requiresSequentialToolCall(2, 2));
        assertFalse(AgentRunner.requiresSequentialToolCall(0, 0));
    }

    @Test
    public void capabilityVerificationStagesOneToolPerRound() throws Exception {
        List<JSONObject> tools = AgentRunner.buildToolDefinitions();
        assertEquals(java.util.Collections.singletonList("get_app_info"),
                names(AgentRunner.selectVerificationToolsForRound(tools, 0)));
        assertEquals(java.util.Collections.singletonList("inspect_project"),
                names(AgentRunner.selectVerificationToolsForRound(tools, 1)));
        assertTrue(AgentRunner.selectVerificationToolsForRound(tools, 2).isEmpty());
    }

    @Test
    public void extractedApkRequiresIntentRelevantEvidenceBeforeFinalAnswer() {
        List<String> screenEvidence = AgentRunner.requiredProjectEvidenceTools(
                "Extracted Android APK", "Explain how the main screens communicate "
                        + "with the data layer.");
        assertEquals(java.util.Arrays.asList("analyze_dex", "inspect_resources"),
                screenEvidence);
        assertFalse(AgentRunner.projectEvidenceToolsComplete("Extracted Android APK",
                "Explain how the main screens communicate with the data layer.",
                new java.util.HashSet<>(java.util.Collections.singletonList("analyze_dex"))));
        assertTrue(AgentRunner.projectEvidenceToolsComplete("Extracted Android APK",
                "Explain how the main screens communicate with the data layer.",
                new java.util.HashSet<>(screenEvidence)));
        assertEquals(java.util.Arrays.asList("inspect_manifest", "analyze_dex"),
                AgentRunner.requiredProjectEvidenceTools("Extracted Android APK",
                        "Find the main application entry point and explain how the app starts."));
    }

    private void assertFits(List<JSONObject> allTools, String prompt) throws Exception {
        List<JSONObject> tools = AgentRunner.selectLocalToolDefinitions(allTools, prompt);
        List<JSONObject> messages = Arrays.asList(
                new JSONObject().put("role", "system")
                        .put("content", AgentRunner.SYSTEM_INSTRUCTIONS),
                new JSONObject().put("role", "user").put("content", prompt));
        AgentTokenBudgeter.fit(messages, tools, 4096);
    }

    private String repeat(char value, int count) {
        char[] chars = new char[count];
        java.util.Arrays.fill(chars, value);
        return new String(chars);
    }

    private boolean containsTool(List<JSONObject> tools, String expected) {
        for (JSONObject tool : tools) {
            if (expected.equals(tool.optString("name"))) return true;
        }
        return false;
    }

    private JSONObject findTool(List<JSONObject> tools, String expected) {
        for (JSONObject tool : tools) {
            if (expected.equals(tool.optString("name"))) return tool;
        }
        return null;
    }

    private List<String> names(List<JSONObject> tools) {
        List<String> names = new java.util.ArrayList<>();
        for (JSONObject tool : tools) names.add(tool.optString("name"));
        return names;
    }

    private void assertToolPresent(List<JSONObject> tools, String expected) {
        assertTrue("missing " + expected, containsTool(tools, expected));
    }
}
