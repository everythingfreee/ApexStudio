package com.shaheer.apexstudio.utils.ai;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import com.shaheer.apexstudio.utils.ai.litert.LocalModelRecord;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

final class LocalAgentCapabilityVerifier {

    interface Progress {
        void onStage(String stage);
    }

    interface Cancellation {
        boolean isCancelled();
    }

    private enum ApprovalMode {
        REJECT,
        APPROVE,
        REJECT_UNEXPECTED
    }

    private static final String ORIGINAL_CONTENT = "ORIGINAL_VALUE\n";
    private static final long RUN_TIMEOUT_MINUTES = 3;
    static final String SEQUENTIAL_VERIFICATION_PROMPT =
            "First call get_app_info exactly once with no arguments. Wait for its result. "
                    + "In a later response call inspect_project exactly once with no arguments. "
                    + "Wait for that result, then reply with the exact marker APEX_APP_INFO_OK "
                    + "and the filename agent_probe.txt. Do not call multiple tools in one "
                    + "response.";

    private final Context context;
    private final LocalAIProvider provider;
    private final LocalModelRecord record;
    private final File workspace;
    private final File probeFile;
    private final AtomicReference<AgentRunner> activeRunner = new AtomicReference<>();

    LocalAgentCapabilityVerifier(Context context, LocalAIProvider provider,
                                 LocalModelRecord record) throws IOException {
        if (context == null || provider == null || record == null
                || record.modelFile == null || record.modelFile.getParentFile() == null
                || record.modelFile.getParentFile().getParentFile() == null) {
            throw new IllegalArgumentException("The on-device verification dependencies are missing.");
        }
        this.context = context.getApplicationContext();
        this.provider = provider;
        this.record = record;
        File modelsDirectory = record.modelFile.getParentFile().getParentFile();
        workspace = new File(modelsDirectory,
                "verification-" + UUID.randomUUID().toString());
        if (!workspace.mkdir()) {
            throw new IOException("Unable to create the isolated Agent verification workspace.");
        }
        probeFile = new File(workspace, "agent_probe.txt");
    }

    void cancel() {
        AgentRunner runner = activeRunner.get();
        if (runner != null) runner.cancel();
    }

    void verify(Progress progress, Cancellation cancellation) throws Exception {
        try {
            writeProbe(ORIGINAL_CONTENT);
            progress.onStage("Testing sequential tool calls through AgentRunner.");
            RunResult sequence = run(SEQUENTIAL_VERIFICATION_PROMPT,
                    ApprovalMode.REJECT_UNEXPECTED, false,
                    progress, cancellation,
                    java.util.Arrays.asList("get_app_info", "inspect_project"), 2);
            verifySequentialTranscript(sequence);

            checkCancelled(cancellation);
            progress.onStage("Testing inference cancellation and recovery.");
            RunResult cancelled = run("Do not call any tools. Write a long explanation of the "
                    + "verification workspace and its contents.", ApprovalMode.REJECT_UNEXPECTED,
                    true, progress, cancellation,
                    java.util.Collections.singletonList("get_app_info"));
            if (!cancelled.cancelled || !cancelled.approvals.isEmpty()
                    || containsActivity(cancelled, AgentRunner.ActivityStage.TOOL_SELECTED)) {
                throw new IOException("Agent cancellation did not stop generation before execution.");
            }
            RunResult recovered = run("Do not call tools. Reply exactly "
                    + "APEX_AGENT_CANCEL_RECOVERY_OK.", ApprovalMode.REJECT_UNEXPECTED, false,
                    progress, cancellation,
                    java.util.Collections.singletonList("get_app_info"));
            if (!recovered.response.contains("APEX_AGENT_CANCEL_RECOVERY_OK")) {
                throw new IOException("The local Agent did not recover after cancelled inference.");
            }
        } finally {
            activeRunner.set(null);
            deleteWorkspace();
        }
    }

    private RunResult run(String prompt, ApprovalMode approvalMode, boolean cancelOnGeneration,
                          Progress progress, Cancellation cancellation,
                          List<String> allowedTools) throws Exception {
        return run(prompt, approvalMode, cancelOnGeneration, progress, cancellation,
                allowedTools, 0);
    }

    private RunResult run(String prompt, ApprovalMode approvalMode, boolean cancelOnGeneration,
                          Progress progress, Cancellation cancellation,
                          List<String> allowedTools, int requiredSequentialToolCalls)
            throws Exception {
        checkCancelled(cancellation);
        RunResult result = new RunResult();
        List<JSONObject> conversation = new ArrayList<>();
        CountDownLatch terminal = new CountDownLatch(1);
        AtomicBoolean cancellationTriggered = new AtomicBoolean();
        AtomicReference<AgentRunner> runnerReference = new AtomicReference<>();
        AgentRunner.Listener listener = new AgentRunner.Listener() {
            @Override
            public void onProgress(String message) {
                progress.onStage(message);
            }

            @Override
            public void onActivity(AgentRunner.Activity activity) {
                result.activities.add(activity.stage);
                progress.onStage(activity.stage.name().toLowerCase(java.util.Locale.ROOT)
                        .replace('_', ' '));
                if (cancelOnGeneration && activity.stage == AgentRunner.ActivityStage.GENERATING
                        && cancellationTriggered.compareAndSet(false, true)) {
                    AgentRunner runner = runnerReference.get();
                    if (runner != null) {
                        new Handler(Looper.getMainLooper()).postDelayed(runner::cancel, 100);
                    }
                }
                if (activity.stage == AgentRunner.ActivityStage.CANCELLED) {
                    result.cancelled = true;
                    terminal.countDown();
                }
            }

            @Override
            public void onExecutionTranscript(String transcript) {
                result.transcript = transcript;
            }

            @Override
            public void onApprovalRequired(AgentEngine.PendingChange change,
                                           AgentRunner.ApprovalResponse response) {
                boolean expectedTarget = false;
                try {
                    expectedTarget = change != null && probeFile.getCanonicalFile().equals(
                            change.file.getCanonicalFile());
                } catch (IOException ignored) {
                    result.unexpectedApproval = true;
                }
                boolean approved = expectedTarget && approvalMode == ApprovalMode.APPROVE;
                if (!expectedTarget || approvalMode == ApprovalMode.REJECT_UNEXPECTED) {
                    result.unexpectedApproval = true;
                }
                result.approvals.add(approved);
                progress.onStage(approved ? "Verification approval granted."
                        : "Verification change rejected.");
                response.respond(approved);
            }

            @Override
            public void onComplete(String response) {
                result.response = response == null ? "" : response;
                terminal.countDown();
            }

            @Override
            public void onError(String message) {
                result.error = message == null ? "AgentRunner failed." : message;
                terminal.countDown();
            }
        };
        AgentRunner runner = new AgentRunner(context, workspace,
                new LocalAgentModelProvider(provider, record.id, this), conversation, listener,
                allowedTools, requiredSequentialToolCalls);
        runnerReference.set(runner);
        activeRunner.set(runner);
        runner.start(prompt);
        try {
            if (!terminal.await(RUN_TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
                runner.cancel();
                throw new IOException("The on-device Agent verification timed out.");
            }
        } catch (InterruptedException exception) {
            runner.cancel();
            Thread.currentThread().interrupt();
            throw exception;
        } finally {
            activeRunner.compareAndSet(runner, null);
        }
        checkCancelled(cancellation);
        if (result.error != null) {
            throw new IOException("AgentRunner verification failed: " + result.error);
        }
        if (!cancelOnGeneration && result.response.isEmpty()) {
            throw new IOException("AgentRunner completed without a final response.");
        }
        return result;
    }

    private void verifySequentialTranscript(RunResult result) throws Exception {
        if (result.transcript == null) {
            throw new IOException("AgentRunner did not persist the sequential tool transcript.");
        }
        JSONObject root = new JSONObject(result.transcript);
        JSONArray messages = root.optJSONArray("messages");
        if (messages == null) {
            throw new IOException("The sequential tool transcript is malformed.");
        }
        List<ObservedCall> calls = new ArrayList<>();
        List<JSONObject> toolResults = new ArrayList<>();
        String finalAssistantText = "";
        for (int index = 0; index < messages.length(); index++) {
            JSONObject message = messages.optJSONObject(index);
            if (message == null) continue;
            String role = message.optString("role");
            if ("assistant".equals(role)) {
                JSONArray toolCalls = message.optJSONArray("tool_calls");
                if (toolCalls != null) {
                    for (int callIndex = 0; callIndex < toolCalls.length(); callIndex++) {
                        JSONObject call = toolCalls.optJSONObject(callIndex);
                        JSONObject function = call == null ? null
                                : call.optJSONObject("function");
                        if (function == null) continue;
                        calls.add(new ObservedCall(index, call.optString("id"),
                                function.optString("name"),
                                function.optJSONObject("arguments")));
                    }
                } else {
                    finalAssistantText = message.optString("content");
                }
            } else if ("tool".equals(role)) {
                toolResults.add(message);
            }
        }
        if (calls.size() != 2 || calls.get(0).assistantMessageIndex
                == calls.get(1).assistantMessageIndex
                || !"get_app_info".equals(calls.get(0).name)
                || !"inspect_project".equals(calls.get(1).name)
                || calls.get(0).arguments == null || calls.get(0).arguments.length() != 0
                || calls.get(1).arguments == null || calls.get(1).arguments.length() != 0
                || calls.get(0).id.isEmpty() || calls.get(1).id.isEmpty()
                || calls.get(0).id.equals(calls.get(1).id)) {
            throw new IOException("Gemma did not make two distinct sequential zero-argument calls.");
        }
        if (toolResults.size() != 2) {
            throw new IOException("AgentRunner did not return both sequential tool results.");
        }
        JSONObject appInfo = toolResultFor(toolResults, calls.get(0));
        JSONObject projectInfo = toolResultFor(toolResults, calls.get(1));
        if (!"ok".equals(appInfo.optString("status"))
                || !"APEX_APP_INFO_OK".equals(appInfo.optString("result"))) {
            throw new IOException("The get_app_info result did not survive the Agent round trip.");
        }
        JSONArray files = projectInfo.optJSONArray("files");
        if (!"ok".equals(projectInfo.optString("status"))
                || !contains(files, probeFile.getName())) {
            throw new IOException("The inspect_project result did not survive the Agent round trip.");
        }
        if (!finalAssistantText.contains("APEX_APP_INFO_OK")
                || !finalAssistantText.contains(probeFile.getName())) {
            throw new IOException("Gemma did not use both sequential tool results in its final reply.");
        }
        if (!result.response.contains("2 tools executed")) {
            throw new IOException("AgentRunner did not execute both sequential operations.");
        }
        for (AgentRunner.ActivityStage stage : result.activities) {
            if (stage == AgentRunner.ActivityStage.WAITING_APPROVAL) {
                throw new IOException("The read-only sequential workflow unexpectedly requested an edit.");
            }
        }
    }

    private JSONObject toolResultFor(List<JSONObject> results, ObservedCall call)
            throws Exception {
        for (JSONObject message : results) {
            if (call.id.equals(message.optString("tool_call_id"))
                    && call.name.equals(message.optString("name"))) {
                return new JSONObject(message.getString("content"));
            }
        }
        throw new IOException("A sequential tool result did not match its originating call.");
    }

    private boolean containsActivity(RunResult result, AgentRunner.ActivityStage stage) {
        return result.activities.contains(stage);
    }

    private boolean contains(JSONArray values, String expected) {
        if (values == null) return false;
        for (int index = 0; index < values.length(); index++) {
            if (expected.equals(values.optString(index))) return true;
        }
        return false;
    }

    private void checkCancelled(Cancellation cancellation) throws IOException {
        if (cancellation.isCancelled()) {
            throw new java.util.concurrent.CancellationException(
                    "Local Agent capability verification was cancelled.");
        }
    }

    private void writeProbe(String contents) throws IOException {
        try (FileOutputStream output = new FileOutputStream(probeFile, false)) {
            output.write(contents.getBytes(StandardCharsets.UTF_8));
            output.getFD().sync();
        }
    }

    private void deleteWorkspace() throws IOException {
        File modelsDirectory = record.modelFile.getParentFile().getParentFile();
        String parent = modelsDirectory.getCanonicalPath() + File.separator;
        String root = workspace.getCanonicalPath();
        if (!root.startsWith(parent) || !workspace.getName().startsWith("verification-")) {
            throw new IOException("Refusing to remove an unsafe verification workspace.");
        }
        deleteTree(workspace);
    }

    private void deleteTree(File file) throws IOException {
        boolean symbolicLink;
        try {
            symbolicLink = OsConstants.S_ISLNK(Os.lstat(file.getPath()).st_mode);
        } catch (ErrnoException exception) {
            throw new IOException("Unable to inspect a verification workspace entry.", exception);
        }
        if (symbolicLink) {
            if (!file.delete()) throw new IOException("Unable to remove a verification symlink.");
            return;
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children == null) throw new IOException("Unable to list verification workspace files.");
            for (File child : children) deleteTree(child);
        }
        if (file.exists() && !file.delete()) {
            throw new IOException("Unable to clean a verification workspace artifact.");
        }
    }

    private static final class RunResult {
        final List<AgentRunner.ActivityStage> activities = new ArrayList<>();
        final List<Boolean> approvals = new ArrayList<>();
        volatile String transcript;
        volatile String response = "";
        volatile String error;
        volatile boolean unexpectedApproval;
        volatile boolean cancelled;
    }

    private static final class ObservedCall {
        final int assistantMessageIndex;
        final String id;
        final String name;
        final JSONObject arguments;

        ObservedCall(int assistantMessageIndex, String id, String name, JSONObject arguments) {
            this.assistantMessageIndex = assistantMessageIndex;
            this.id = id == null ? "" : id;
            this.name = name;
            this.arguments = arguments;
        }
    }
}
