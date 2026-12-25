package com.shaheer.apexstudio.utils.ai;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class AgentTokenBudgeter {

    public static final int OUTPUT_RESERVE_TOKENS = 512;
    public static final int SAFETY_RESERVE_TOKENS = 256;
    private static final String OMITTED_TURNS =
            "[Earlier complete Agent turns omitted to fit the local model context. "
                    + "Completed operations remain in the saved execution history.]";

    public static final class Result {
        public final List<JSONObject> messages;
        public final int inputUpperBoundTokens;
        public final int inputBudgetTokens;
        public final int schemaUpperBoundTokens;
        public final int systemUpperBoundTokens;
        public final int historyUpperBoundTokens;
        public final int omittedMessages;

        Result(List<JSONObject> messages, int inputUpperBoundTokens, int inputBudgetTokens,
               int schemaUpperBoundTokens, int systemUpperBoundTokens,
               int historyUpperBoundTokens, int omittedMessages) {
            this.messages = messages;
            this.inputUpperBoundTokens = inputUpperBoundTokens;
            this.inputBudgetTokens = inputBudgetTokens;
            this.schemaUpperBoundTokens = schemaUpperBoundTokens;
            this.systemUpperBoundTokens = systemUpperBoundTokens;
            this.historyUpperBoundTokens = historyUpperBoundTokens;
            this.omittedMessages = omittedMessages;
        }
    }

    private AgentTokenBudgeter() {}

    public static Result fit(List<JSONObject> source, List<JSONObject> tools, int contextTokens)
            throws Exception {
        if (source == null || source.isEmpty() || tools == null || contextTokens <= 0) {
            throw new IllegalArgumentException("Local Agent context information is incomplete.");
        }
        validateToolHistory(source);
        int inputBudget = contextTokens - OUTPUT_RESERVE_TOKENS - SAFETY_RESERVE_TOKENS;
        if (inputBudget <= 0) {
            throw new IllegalArgumentException("The model context is too small for Agent mode.");
        }
        List<JSONObject> system = new ArrayList<>();
        List<List<JSONObject>> turns = new ArrayList<>();
        List<JSONObject> currentTurn = null;
        for (JSONObject original : source) {
            if (original == null) continue;
            JSONObject message = new JSONObject(original.toString());
            String role = message.optString("role");
            if ("system".equals(role)) {
                system.add(message);
            } else if ("user".equals(role)) {
                if (currentTurn != null) turns.add(currentTurn);
                currentTurn = new ArrayList<>();
                currentTurn.add(message);
            } else {
                if (currentTurn == null) {
                    throw new IllegalArgumentException(
                            "Local Agent history has an operation without a user request.");
                }
                currentTurn.add(message);
            }
        }
        if (currentTurn != null) turns.add(currentTurn);
        if (turns.isEmpty()) {
            throw new IllegalArgumentException("Local Agent history has no user request.");
        }

        int schemaTokens = upperBoundTokens(new JSONObject().put("tools", tools));
        int systemTokens = upperBoundTokens(system);
        if ((long) schemaTokens + systemTokens >= inputBudget) {
            throw new IllegalArgumentException(
                    "Agent instructions and tool schemas exceed the local model context budget.");
        }
        int omitted = 0;
        long markerTokens = upperBoundTokens(OMITTED_TURNS);
        while (usedTokens(schemaTokens, systemTokens, turns, omitted, markerTokens) > inputBudget
                && turns.size() > 1) {
            List<JSONObject> removed = turns.remove(0);
            omitted += removed.size();
        }
        long usedTokens = usedTokens(schemaTokens, systemTokens, turns, omitted, markerTokens);
        if (usedTokens > inputBudget) {
            List<JSONObject> activeTurn = turns.get(turns.size() - 1);
            boolean preserveEditEvidence = isEditRequest(activeTurn);
            if (summarizeCompletedReadOnlyToolCalls(activeTurn, preserveEditEvidence)) {
                usedTokens = usedTokens(schemaTokens, systemTokens, turns, omitted,
                        markerTokens);
            }
            if (usedTokens > inputBudget && compactToolCallNarration(activeTurn)) {
                usedTokens = usedTokens(schemaTokens, systemTokens, turns, omitted,
                        markerTokens);
            }
            int[] olderResultLimits = {900, 600, 360, 220};
            for (int limit : olderResultLimits) {
                if (usedTokens <= inputBudget) break;
                compactToolResults(activeTurn, limit, true);
                usedTokens = usedTokens(schemaTokens, systemTokens, turns, omitted, markerTokens);
            }
            if (usedTokens > inputBudget) {
                int[] latestResultLimits = {900, 600, 360, 220};
                for (int limit : latestResultLimits) {
                    compactToolResults(activeTurn, limit, false);
                    usedTokens = usedTokens(schemaTokens, systemTokens, turns, omitted,
                            markerTokens);
                    if (usedTokens <= inputBudget) break;
                }
            }
        }
        if (usedTokens > inputBudget) {
            throw new IllegalArgumentException(
                    "The current Agent turn and outstanding tool results exceed the local "
                            + "model context budget (estimated " + usedTokens
                            + " tokens; input budget " + inputBudget + ", schemas "
                            + schemaTokens + ", system " + systemTokens + ", history "
                            + (usedTokens - schemaTokens - systemTokens) + ").");
        }
        List<JSONObject> result = new ArrayList<>(system);
        if (omitted > 0) {
            result.add(new JSONObject().put("role", "system").put("content", OMITTED_TURNS));
        }
        for (List<JSONObject> turn : turns) result.addAll(turn);
        int historyTokens = (int) usedTokens - schemaTokens - systemTokens;
        return new Result(result, (int) usedTokens, inputBudget, schemaTokens,
                systemTokens, historyTokens, omitted);
    }

    private static long usedTokens(int schemaTokens, int systemTokens,
                                   List<List<JSONObject>> turns, int omitted,
                                   long markerTokens) {
        long used = (long) schemaTokens + systemTokens
                + (omitted > 0 ? markerTokens : 0);
        for (List<JSONObject> turn : turns) used += upperBoundTokens(turn);
        return used;
    }

    private static void compactToolResults(List<JSONObject> messages, int maxTextChars,
                                           boolean keepLatest)
            throws org.json.JSONException {
        int latestTool = -1;
        for (int index = 0; index < messages.size(); index++) {
            JSONObject message = messages.get(index);
            if (!"tool".equals(message.optString("role"))) continue;
            latestTool = index;
        }
        for (int index = 0; index < messages.size(); index++) {
            JSONObject message = messages.get(index);
            if (!"tool".equals(message.optString("role"))
                    || keepLatest && index == latestTool) {
                continue;
            }
            String content = message.optString("content", "");
            message.put("content", compactResult(content, maxTextChars));
        }
    }

    private static boolean compactToolCallNarration(List<JSONObject> messages)
            throws org.json.JSONException {
        boolean changed = false;
        for (JSONObject message : messages) {
            if (!"assistant".equals(message.optString("role"))
                    || message.optJSONArray("tool_calls") == null
                    || message.optString("content").isEmpty()) {
                continue;
            }
            message.put("content", "");
            changed = true;
        }
        return changed;
    }

    private static boolean summarizeCompletedReadOnlyToolCalls(List<JSONObject> messages,
                                                               boolean preserveEditEvidence)
            throws org.json.JSONException {
        int latestCallMessage = -1;
        Map<String, JSONObject> toolResults = new HashMap<>();
        for (int index = 0; index < messages.size(); index++) {
            JSONObject message = messages.get(index);
            if ("assistant".equals(message.optString("role"))
                    && message.optJSONArray("tool_calls") != null) {
                latestCallMessage = index;
            } else if ("tool".equals(message.optString("role"))) {
                toolResults.put(message.optString("tool_call_id"), message);
            }
        }
        if (latestCallMessage <= 0) return false;

        Map<Integer, Set<String>> completedGroups = new HashMap<>();
        StringBuilder summary = new StringBuilder(
                "Earlier completed read-only tool results (summarized for context):");
        boolean summaryCapped = false;
        for (int index = 0; index < latestCallMessage; index++) {
            JSONObject message = messages.get(index);
            if (!"assistant".equals(message.optString("role"))) continue;
            org.json.JSONArray calls = message.optJSONArray("tool_calls");
            if (calls == null || calls.length() == 0) continue;
            Set<String> ids = new HashSet<>();
            List<String> operationSummaries = new ArrayList<>();
            boolean eligible = true;
            for (int callIndex = 0; callIndex < calls.length(); callIndex++) {
                JSONObject call = calls.optJSONObject(callIndex);
                JSONObject function = call == null ? null : call.optJSONObject("function");
                String id = call == null ? "" : call.optString("id");
                String name = function == null ? "" : function.optString("name");
                JSONObject result = toolResults.get(id);
                if (!isReadOnlyTool(name) || result == null
                        || !name.equals(result.optString("name"))
                        || preserveEditEvidence && isEditEvidenceTool(name)) {
                    eligible = false;
                    break;
                }
                JSONObject data;
                try {
                    data = new JSONObject(result.optString("content", ""));
                } catch (org.json.JSONException exception) {
                    eligible = false;
                    break;
                }
                ids.add(id);
                operationSummaries.add(summarizeReadOnlyResult(name, data));
            }
            if (!eligible) continue;
            completedGroups.put(index, ids);
            for (String operation : operationSummaries) {
                if (summaryCapped) break;
                if (summary.length() + operation.length() + 2 > 600) {
                    summary.append("\nAdditional completed results remain in the saved transcript.");
                    summaryCapped = true;
                    break;
                }
                summary.append('\n').append(operation);
            }
        }
        if (completedGroups.isEmpty()) return false;

        Set<String> summarizedIds = new HashSet<>();
        for (Set<String> ids : completedGroups.values()) summarizedIds.addAll(ids);
        List<JSONObject> summarizedMessages = new ArrayList<>();
        boolean insertedSummary = false;
        for (int index = 0; index < messages.size(); index++) {
            JSONObject message = messages.get(index);
            Set<String> group = completedGroups.get(index);
            if (group != null) {
                if (!insertedSummary) {
                    summarizedMessages.add(new JSONObject().put("role", "assistant")
                            .put("content", summary.toString()));
                    insertedSummary = true;
                }
                continue;
            }
            if ("tool".equals(message.optString("role"))
                    && summarizedIds.contains(message.optString("tool_call_id"))) continue;
            summarizedMessages.add(message);
        }
        messages.clear();
        messages.addAll(summarizedMessages);
        return true;
    }

    private static boolean isEditRequest(List<JSONObject> messages) {
        String request = "";
        for (int index = messages.size() - 1; index >= 0; index--) {
            JSONObject message = messages.get(index);
            if ("user".equals(message.optString("role"))) {
                request = message.optString("content", "").toLowerCase(java.util.Locale.ROOT);
                break;
            }
        }
        for (String verb : new String[]{"edit", "change", "modify", "update", "replace",
                "patch", "create", "write", "refactor", "fix", "add", "remove", "delete"}) {
            if (request.contains(verb)) return true;
        }
        return false;
    }

    private static boolean isEditEvidenceTool(String name) {
        return "read_file".equals(name) || "search_code".equals(name)
                || "file_search".equals(name) || "inspect_resources".equals(name);
    }

    private static boolean isReadOnlyTool(String name) {
        return "get_app_info".equals(name) || "file_search".equals(name)
                || "search_code".equals(name) || "read_file".equals(name)
                || "inspect_project".equals(name) || "inspect_manifest".equals(name)
                || "inspect_resources".equals(name) || "analyze_dex".equals(name);
    }

    private static String summarizeReadOnlyResult(String name, JSONObject result) {
        StringBuilder summary = new StringBuilder(name)
                .append(" status=").append(result.optString("status", "unknown"));
        for (String key : new String[]{"path", "project_type", "format", "count", "listed"}) {
            if (result.has(key)) summary.append(' ').append(key).append('=')
                    .append(result.optString(key));
        }
        String text = result.optString("summary",
                result.optString("content", result.optString("manifest", "")));
        if (!text.isEmpty()) {
            summary.append(" evidence=").append(text, 0, Math.min(100, text.length()));
        }
        org.json.JSONArray files = result.optJSONArray("files");
        if (files != null && files.length() > 0) {
            summary.append(" files=");
            for (int index = 0; index < Math.min(2, files.length()); index++) {
                if (index > 0) summary.append(',');
                summary.append(files.optString(index));
            }
        }
        org.json.JSONArray matches = result.optJSONArray("results");
        if (matches != null && matches.length() > 0) {
            Object firstMatch = matches.opt(0);
            String firstResult = firstMatch == null ? "" : firstMatch.toString();
            summary.append(" first_result=")
                    .append(firstResult, 0, Math.min(100, firstResult.length()));
        }
        return summary.length() <= 220 ? summary.toString()
                : summary.substring(0, 217) + "...";
    }

    private static String compactResult(String content, int maxTextChars) {
        try {
            JSONObject original = new JSONObject(content);
            JSONObject compact = new JSONObject();
            String[] scalarKeys = {"status", "message", "path", "workspace", "project_type",
                    "listed", "files_scanned", "count", "truncated", "bytes_scanned",
                    "format"};
            for (String key : scalarKeys) {
                if (original.has(key)) compact.put(key, original.get(key));
            }
            copyText(original, compact, "content", maxTextChars);
            copyText(original, compact, "manifest", maxTextChars);
            copyText(original, compact, "summary", maxTextChars);
            int itemLimit = Math.max(1, maxTextChars / 120);
            copyArray(original, compact, "directories", itemLimit);
            copyArray(original, compact, "files", itemLimit);
            copyArray(original, compact, "warnings", 3);
            copyResults(original, compact, Math.min(4, itemLimit));
            copyObject(original, compact, "details", Math.min(8, itemLimit));
            compact.put("context_truncated", true);
            return compact.toString();
        } catch (org.json.JSONException e) {
            int end = Math.min(content.length(), maxTextChars);
            return content.substring(0, end) + " [context summary truncated]";
        }
    }

    private static void copyText(JSONObject source, JSONObject target, String key, int maxChars)
            throws org.json.JSONException {
        String text = source.optString(key, null);
        if (text == null) return;
        int end = Math.min(text.length(), maxChars);
        if (end > 0 && end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))
                && Character.isLowSurrogate(text.charAt(end))) end--;
        target.put(key, text.substring(0, end) + (text.length() > end ? " [truncated]" : ""));
    }

    private static void copyArray(JSONObject source, JSONObject target, String key, int maxItems)
            throws org.json.JSONException {
        org.json.JSONArray values = source.optJSONArray(key);
        if (values == null) return;
        org.json.JSONArray compact = new org.json.JSONArray();
        for (int index = 0; index < Math.min(values.length(), maxItems); index++) {
            compact.put(values.get(index));
        }
        target.put(key, compact);
        if (values.length() > maxItems) target.put("context_truncated", true);
    }

    private static void copyResults(JSONObject source, JSONObject target, int maxItems)
            throws org.json.JSONException {
        org.json.JSONArray values = source.optJSONArray("results");
        if (values == null) return;
        org.json.JSONArray compact = new org.json.JSONArray();
        for (int index = 0; index < Math.min(values.length(), maxItems); index++) {
            Object value = values.get(index);
            if (!(value instanceof JSONObject)) {
                compact.put(value);
                continue;
            }
            JSONObject original = (JSONObject) value;
            JSONObject result = new JSONObject();
            String[] keys = {"path", "name", "id", "line", "match_type", "snippet", "value"};
            for (String key : keys) {
                if (!original.has(key)) continue;
                Object field = original.get(key);
                if (field instanceof String && ((String) field).length() > 180) {
                    field = ((String) field).substring(0, 180) + " [truncated]";
                }
                result.put(key, field);
            }
            compact.put(result);
        }
        target.put("results", compact);
        if (values.length() > compact.length()) target.put("context_truncated", true);
    }

    private static void copyObject(JSONObject source, JSONObject target, String key, int maxItems)
            throws org.json.JSONException {
        JSONObject values = source.optJSONObject(key);
        if (values == null) return;
        JSONObject compact = new JSONObject();
        Iterator<String> keys = values.keys();
        int copied = 0;
        while (keys.hasNext() && copied < maxItems) {
            String name = keys.next();
            Object value = values.get(name);
            if (value instanceof String && ((String) value).length() > 180) {
                value = ((String) value).substring(0, 180) + " [truncated]";
            }
            compact.put(name, value);
            copied++;
        }
        target.put(key, compact);
        if (keys.hasNext()) target.put("context_truncated", true);
    }

    public static int upperBoundTokens(JSONObject value) {
        return upperBoundTokens(value == null ? null : value.toString());
    }

    private static void validateToolHistory(List<JSONObject> source) {
        Map<String, String> pending = new HashMap<>();
        for (JSONObject message : source) {
            if (message == null) continue;
            String role = message.optString("role");
            if ("assistant".equals(role)) {
                org.json.JSONArray calls = message.optJSONArray("tool_calls");
                if (calls == null) continue;
                for (int index = 0; index < calls.length(); index++) {
                    JSONObject call = calls.optJSONObject(index);
                    JSONObject function = call == null ? null : call.optJSONObject("function");
                    String id = call == null ? "" : call.optString("id", "");
                    String name = function == null ? "" : function.optString("name", "");
                    if (id.trim().isEmpty() || name.trim().isEmpty()
                            || pending.put(id, name) != null) {
                        throw new IllegalArgumentException(
                                "Local Agent history contains an invalid or duplicate tool call.");
                    }
                }
            } else if ("tool".equals(role)) {
                String id = message.optString("tool_call_id", "");
                String name = message.optString("name", "");
                String expectedName = pending.remove(id);
                if (expectedName == null || !expectedName.equals(name)) {
                    throw new IllegalArgumentException(
                            "Local Agent history contains a tool result without its originating "
                                    + "call.");
                }
            } else if ("user".equals(role) && !pending.isEmpty()) {
                throw new IllegalArgumentException(
                        "Local Agent history has an outstanding tool operation.");
            }
        }
        if (!pending.isEmpty()) {
            throw new IllegalArgumentException(
                    "Local Agent history has an outstanding tool operation.");
        }
    }

    private static int upperBoundTokens(List<JSONObject> values) {
        long total = 0;
        for (JSONObject value : values) total += upperBoundTokens(value);
        return (int) Math.min(Integer.MAX_VALUE, total);
    }

    private static int upperBoundTokens(String value) {
        if (value == null || value.isEmpty()) return 0;
        long tokens = (long) value.getBytes(StandardCharsets.UTF_8).length + 8L;
        return (int) Math.min(Integer.MAX_VALUE, tokens);
    }
}
