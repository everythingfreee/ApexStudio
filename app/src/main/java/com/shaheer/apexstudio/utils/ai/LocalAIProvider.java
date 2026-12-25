package com.shaheer.apexstudio.utils.ai;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.shaheer.apexstudio.utils.ai.litert.LiteRtModelMetadata;
import com.shaheer.apexstudio.utils.ai.litert.LiteRtModelRuntime;
import com.shaheer.apexstudio.utils.ai.litert.LocalModelLibrary;
import com.shaheer.apexstudio.utils.ai.litert.LocalModelRecord;

import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public final class LocalAIProvider implements ChatProvider {

    private static final long CANCELLATION_WAIT_SECONDS = 30;
    private static final Semaphore PROCESS_ENGINE_SLOT = new Semaphore(1);
    private static volatile LocalAIProvider instance;

    public interface Runtime {
        LiteRtModelMetadata inspect(File modelFile) throws Exception;
        Engine openCpuEngine(File modelFile) throws Exception;
    }

    public ModelOperation selectModel(String id, OperationCallback<LocalModelRecord> callback) {
        if (id == null || id.trim().isEmpty()) {
            throw new IllegalArgumentException("Select an imported local model.");
        }
        if (callback == null) throw new IllegalArgumentException("A model-selection listener is required.");
        TaskOperation operation = new TaskOperation(callback);
        operation.future = operations.submit(() -> {
            try {
                if (operation.isCancelled()) return;
                if (agentInferenceActive.get()) {
                    throw new IllegalStateException(
                            "Wait for or cancel the active local Agent inference first.");
                }
                stopActiveGeneration();
                LocalModelRecord record = library.getModel(id);
                if (record == null) {
                    throw new IllegalStateException("The selected local model is not in the library.");
                }
                if (activeEngine != null && record.id.equals(getActiveModelId())) {
                    activeModel = record;
                    deliver(callback, record);
                    return;
                }
                library.verifyIntegrity(record);
                LiteRtModelMetadata metadata = runtime.inspect(record.modelFile);
                validateForCpu(metadata);
                closeActiveEngine();
                if (operation.isCancelled()) return;
                acquireEngineSlot();
                Engine initialized = null;
                try {
                    initialized = runtime.openCpuEngine(record.modelFile);
                    if (initialized == null) {
                        throw new IllegalStateException(
                                "LiteRT-LM did not initialize a model engine.");
                    }
                    initialized.prepare(ContextBudgeter.outputReserveTokens(
                            metadata.maximumContextTokens));
                    if (operation.isCancelled()) {
                        throw new java.util.concurrent.CancellationException(
                                "Local model selection was cancelled.");
                    }
                    activeEngine = initialized;
                    activeModel = record;
                    engineSlotHeld = true;
                    deliver(callback, record);
                } catch (Exception exception) {
                    if (initialized != null) {
                        try {
                            initialized.close();
                        } catch (RuntimeException closeError) {
                            exception.addSuppressed(closeError);
                        }
                    }
                    try {
                        library.cleanupRuntimeCaches(record);
                    } catch (Exception cleanupError) {
                        exception.addSuppressed(cleanupError);
                    } finally {
                        PROCESS_ENGINE_SLOT.release();
                        engineSlotHeld = false;
                    }
                    throw exception;
                }
            } catch (Exception exception) {
                if (operation.isCancelled()) dispatch(callback::onCancelled);
                else deliverError(callback, safeMessage(exception));
            }
        });
        return operation;
    }

    public interface Engine {
        void prepare(int maxOutputTokens);
        void stream(String prompt, EngineListener listener);
        default AgentModelProvider.Response generateAgentRound(
                List<JSONObject> messages, List<JSONObject> tools, int contextTokens,
                int outputTokens, String conversationId, int responseRound,
                boolean requireToolCall, AgentModelProvider.TextListener textListener)
                throws Exception {
            throw new UnsupportedOperationException(
                    "This LiteRT engine does not implement structured Agent responses.");
        }
        void cancel();
        void close();
    }

    public interface EngineListener {
        void onChunk(String text);
        void onComplete();
        void onError(Throwable error);
    }

    public interface OperationCallback<T> {
        void onSuccess(T value);
        void onError(String message);
        default void onCancelled() {}
    }

    public interface ImportCallback extends OperationCallback<LocalModelRecord> {
        void onProgress(long copiedBytes, long totalBytes);
        default void onStage(LocalModelLibrary.ImportStage stage) {}
        default void onSourceMetadata(String name, String mimeType, long sizeBytes,
                                      long availableBytes) {}
    }

    public interface AgentCapabilityCallback {
        void onProgress(String stage);
        void onComplete(AgentCapabilityRegistry.Result result);
        void onError(String message);
        default void onCancelled() {}
    }

    public interface ModelOperation {
        void cancel();
    }

    private final LocalModelLibrary library;
    private final Runtime runtime;
    private final AgentCapabilityRegistry capabilityRegistry;
    private final Context applicationContext;
    private final Executor callbackExecutor;
    private final ExecutorService operations;
    private volatile Engine activeEngine;
    private volatile LocalModelRecord activeModel;
    private volatile ActiveGeneration activeGeneration;
    private volatile LocalAgentCapabilityVerifier activeCapabilityVerifier;
    private final AtomicBoolean agentInferenceActive = new AtomicBoolean();
    private boolean engineSlotHeld;

    public static LocalAIProvider getInstance(Context context) {
        if (context == null) throw new IllegalArgumentException("Application context is required.");
        LocalAIProvider current = instance;
        if (current != null) return current;
        synchronized (LocalAIProvider.class) {
            current = instance;
            if (current == null) {
                Context appContext = context.getApplicationContext();
                Handler mainHandler = new Handler(Looper.getMainLooper());
                Executor mainExecutor = command -> {
                    if (!mainHandler.post(command)) {
                        throw new IllegalStateException("The main callback queue is unavailable.");
                    }
                };
                try {
                    current = new LocalAIProvider(
                            new File(appContext.getFilesDir(), "local-ai/models"),
                            new LiteRtModelRuntime(), mainExecutor, appContext);
                } catch (java.io.IOException exception) {
                    throw new IllegalStateException(
                            "Unable to initialize the private local model library.", exception);
                }
                instance = current;
            }
        }
        return current;
    }

    public LocalAIProvider(File modelDirectory, Runtime runtime, Executor callbackExecutor)
            throws java.io.IOException {
        this(modelDirectory, runtime, callbackExecutor, null);
    }

    public LocalAIProvider(File modelDirectory, Runtime runtime, Executor callbackExecutor,
                           Context context) throws java.io.IOException {
        if (runtime == null || callbackExecutor == null) {
            throw new IllegalArgumentException("Local AI dependencies must not be null.");
        }
        this.runtime = runtime;
        Context appContext = context == null ? null : context.getApplicationContext();
        this.applicationContext = appContext == null ? context : appContext;
        this.callbackExecutor = callbackExecutor;
        this.library = new LocalModelLibrary(modelDirectory, runtime::inspect);
        this.capabilityRegistry = new AgentCapabilityRegistry(modelDirectory);
        this.operations = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "apex-local-ai");
            thread.setDaemon(true);
            return thread;
        });
    }

    public String getActiveModelId() {
        LocalModelRecord current = activeModel;
        return current == null ? null : current.id;
    }

    public String getActiveModelName() {
        LocalModelRecord current = activeModel;
        return current == null ? null : current.name;
    }

    public AgentCapabilityRegistry.Result getAgentCapabilityState(String id) throws Exception {
        LocalModelRecord record = library.getModel(id);
        if (record == null) throw new IllegalArgumentException("The selected local model is unavailable.");
        return capabilityRegistry.get(record);
    }

    public boolean isAgentEligible(String id) {
        if (id == null || id.trim().isEmpty()) return false;
        try {
            LocalModelRecord record = library.getModel(id);
            return record != null && record.metadata != null
                    && record.metadata.functionCallingSupported
                    && capabilityRegistry.get(record).state == AgentCapabilityRegistry.State.VERIFIED;
        } catch (Exception exception) {
            android.util.Log.e("ApexStudio", "Unable to read local Agent capability state.",
                    exception);
            return false;
        }
    }

    public AgentModelProvider.Response generateAgentRound(
            String modelId, List<JSONObject> messages, List<JSONObject> tools,
            String conversationId, int responseRound, AgentModelProvider.TextListener listener)
            throws Exception {
        return generateAgentRound(modelId, messages, tools, conversationId, responseRound,
                listener, false, null);
    }

    AgentModelProvider.Response generateAgentRound(
            String modelId, List<JSONObject> messages, List<JSONObject> tools,
            String conversationId, int responseRound, AgentModelProvider.TextListener listener,
            boolean requireToolCall) throws Exception {
        return generateAgentRound(modelId, messages, tools, conversationId, responseRound,
                listener, requireToolCall, null);
    }

    AgentModelProvider.Response generateVerificationAgentRound(
            String modelId, List<JSONObject> messages, List<JSONObject> tools,
            String conversationId, int responseRound, AgentModelProvider.TextListener listener,
            boolean requireToolCall, LocalAgentCapabilityVerifier verifier) throws Exception {
        if (verifier == null || activeCapabilityVerifier != verifier) {
            throw new IllegalStateException("The on-device verification session is no longer active.");
        }
        return generateAgentRound(modelId, messages, tools, conversationId, responseRound,
                listener, requireToolCall, verifier);
    }

    private AgentModelProvider.Response generateAgentRound(
            String modelId, List<JSONObject> messages, List<JSONObject> tools,
            String conversationId, int responseRound, AgentModelProvider.TextListener listener,
            boolean requireToolCall, LocalAgentCapabilityVerifier verifier) throws Exception {
        if (!agentInferenceActive.compareAndSet(false, true)) {
            throw new IllegalStateException("A local Agent inference is already running.");
        }
        try {
            if (activeGeneration != null) {
                throw new IllegalStateException(
                        "Cancel the active Local AI Chat request before starting Agent mode.");
            }
            LocalModelRecord record = library.getModel(modelId);
            if (record == null || activeEngine == null || activeModel == null
                    || !record.id.equals(activeModel.id)) {
                throw new IllegalStateException(
                        "Load the selected local model before starting Agent mode.");
            }
            boolean verificationCall = verifier != null
                    && activeCapabilityVerifier == verifier;
            if (!record.metadata.functionCallingSupported
                    || (!verificationCall && !isAgentEligible(record.id))) {
                throw new IllegalStateException(
                        "This model's structured Agent capabilities have not been verified.");
            }
            if (messages == null || tools == null || listener == null) {
                throw new IllegalArgumentException("Local Agent request data is incomplete.");
            }
            return activeEngine.generateAgentRound(messages, tools,
                    record.metadata.maximumContextTokens,
                    Math.min(AgentTokenBudgeter.OUTPUT_RESERVE_TOKENS,
                            ContextBudgeter.outputReserveTokens(
                                    record.metadata.maximumContextTokens)),
                    conversationId, responseRound, requireToolCall, listener);
        } finally {
            agentInferenceActive.set(false);
        }
    }

    public void cancelAgentInference() {
        if (!agentInferenceActive.get()) return;
        Engine engine = activeEngine;
        if (engine != null) engine.cancel();
    }

    public ModelOperation verifyAgentCapabilities(String id, AgentCapabilityCallback callback) {
        if (id == null || id.trim().isEmpty() || callback == null) {
            throw new IllegalArgumentException("A model ID and capability listener are required.");
        }
        TaskOperation operation = new TaskOperation();
        java.util.concurrent.atomic.AtomicReference<LocalAgentCapabilityVerifier> verifierRef =
                new java.util.concurrent.atomic.AtomicReference<>();
        operation.cancelAction = () -> {
            LocalAgentCapabilityVerifier verifier = verifierRef.get();
            if (verifier == null) cancelAgentInference();
            else verifier.cancel();
        };
        operation.future = operations.submit(() -> {
            LocalModelRecord record;
            try {
                record = library.getModel(id);
            } catch (Exception exception) {
                dispatch(() -> callback.onError(safeMessage(exception)));
                return;
            }
            if (record == null) {
                dispatch(() -> callback.onError("The selected model is no longer available."));
                return;
            }
            java.util.concurrent.atomic.AtomicReference<String> stage =
                    new java.util.concurrent.atomic.AtomicReference<>("checking model metadata");
            try {
                if (operation.isCancelled()) {
                    dispatch(callback::onCancelled);
                    return;
                }
                if (record.metadata == null || !record.metadata.functionCallingSupported
                        || !record.metadata.supportsCpuTextInference()
                        || !record.metadata.runtimeRequirementMet()
                        || record.metadata.maximumContextTokens < 2048) {
                    capabilityRegistry.set(record, AgentCapabilityRegistry.State.UNSUPPORTED,
                            "Model metadata does not meet the Local Agent requirements.");
                    AgentCapabilityRegistry.Result result = capabilityRegistry.get(record);
                    dispatch(() -> callback.onComplete(result));
                    return;
                }
                if (applicationContext == null) {
                    throw new IllegalStateException(
                            "Local Agent verification requires the on-device Android runtime.");
                }
                if (activeEngine == null || activeModel == null
                        || !record.id.equals(activeModel.id)) {
                    throw new IllegalStateException(
                            "Select and load this local model before verifying Agent capability.");
                }
                if (activeGeneration != null || agentInferenceActive.get()) {
                    throw new IllegalStateException(
                            "Wait for the current model operation before capability verification.");
                }
                capabilityRegistry.set(record, AgentCapabilityRegistry.State.TESTING,
                        "Testing sequential tool execution, approvals, cancellation, and recovery.");
                LocalAgentCapabilityVerifier verifier =
                        new LocalAgentCapabilityVerifier(applicationContext, this, record);
                verifierRef.set(verifier);
                activeCapabilityVerifier = verifier;
                stage.set("running sequential AgentRunner and AgentEngine verification");
                try {
                    verifier.verify(message -> {
                        stage.set(message);
                        dispatch(() -> callback.onProgress(message));
                    }, operation::isCancelled);
                } finally {
                    if (activeCapabilityVerifier == verifier) activeCapabilityVerifier = null;
                }
                if (operation.isCancelled()) {
                    capabilityRegistry.set(record,
                            AgentCapabilityRegistry.State.FAILED_VERIFICATION,
                            "Capability verification was cancelled.");
                    dispatch(callback::onCancelled);
                    return;
                }
                capabilityRegistry.set(record, AgentCapabilityRegistry.State.VERIFIED,
                        "Sequential AgentRunner tool execution, result round trips, cancellation, "
                                + "approval rejection, approved backup, validation, rollback, and "
                                + "audit checks passed on device.");
                AgentCapabilityRegistry.Result result = capabilityRegistry.get(record);
                dispatch(() -> callback.onComplete(result));
            } catch (java.util.concurrent.CancellationException exception) {
                try {
                    capabilityRegistry.set(record,
                            AgentCapabilityRegistry.State.FAILED_VERIFICATION,
                            "Capability verification was cancelled.");
                } catch (java.io.IOException writeError) {
                    exception.addSuppressed(writeError);
                }
                dispatch(callback::onCancelled);
            } catch (Exception exception) {
                if (operation.isCancelled()) {
                    try {
                        capabilityRegistry.set(record,
                                AgentCapabilityRegistry.State.FAILED_VERIFICATION,
                                "Capability verification was cancelled.");
                    } catch (java.io.IOException writeError) {
                        exception.addSuppressed(writeError);
                    }
                    dispatch(callback::onCancelled);
                    return;
                }
                try {
                    capabilityRegistry.set(record,
                            AgentCapabilityRegistry.State.FAILED_VERIFICATION,
                            "Verification failed during " + stage.get() + " ("
                                    + exception.getClass().getSimpleName() + "): "
                                    + safeMessage(exception));
                } catch (java.io.IOException writeError) {
                    exception.addSuppressed(writeError);
                }
                AgentCapabilityRegistry.Result result;
                try {
                    result = capabilityRegistry.get(record);
                } catch (Exception readError) {
                    exception.addSuppressed(readError);
                    dispatch(() -> callback.onError(safeMessage(exception)));
                    return;
                }
                dispatch(() -> callback.onComplete(result));
            }
        });
        return operation;
    }

    public ModelOperation listModels(OperationCallback<List<LocalModelRecord>> callback) {
        return submit(new TaskOperation(callback), () -> deliver(callback, library.listModels()));
    }

    public ModelOperation importModel(LocalModelLibrary.ModelSource source,
                                      ImportCallback callback) {
        if (source == null || callback == null) {
            throw new IllegalArgumentException("A model file and import listener are required.");
        }
        TaskOperation operation = new TaskOperation(callback);
        AtomicLong lastProgressUpdate = new AtomicLong();
        operation.future = operations.submit(() -> {
            try {
                LocalModelRecord record = library.importModel(source, operation,
                        new LocalModelLibrary.ImportProgress() {
                    @Override
                    public void onProgress(long copied, long total) {
                        long previous = lastProgressUpdate.get();
                        if (!operation.isCancelled() && (copied == total
                                || copied - previous >= 4L * 1024 * 1024)
                                && lastProgressUpdate.compareAndSet(previous, copied)) {
                            dispatch(() -> callback.onProgress(copied, total));
                        }
                    }

                    @Override
                    public void onStage(LocalModelLibrary.ImportStage stage) {
                        if (!operation.isCancelled()) {
                            dispatch(() -> callback.onStage(stage));
                        }
                    }

                    @Override
                    public void onSourceMetadata(String name, String mimeType, long sizeBytes,
                                                 long availableBytes) {
                        if (!operation.isCancelled()) {
                            dispatch(() -> callback.onSourceMetadata(name, mimeType, sizeBytes,
                                    availableBytes));
                        }
                    }
                });
                if (!operation.isCancelled()) deliver(callback, record);
            } catch (Exception exception) {
                if (operation.isCancelled()) {
                    dispatch(callback::onCancelled);
                } else {
                    deliverError(callback, safeMessage(exception));
                }
            }
        });
        return operation;
    }

    public ModelOperation removeModel(String id, OperationCallback<Boolean> callback) {
        return submit(new TaskOperation(callback), () -> {
            String activeId = getActiveModelId();
            library.removeModel(id, activeId);
            deliver(callback, Boolean.TRUE);
        });
    }

    public ModelOperation renameModel(String id, String name,
                                      OperationCallback<LocalModelRecord> callback) {
        return submit(new TaskOperation(callback),
                () -> deliver(callback, library.renameModel(id, name)));
    }

    public ModelOperation unload(OperationCallback<Boolean> callback) {
        TaskOperation operation = new TaskOperation(callback);
        cancelCurrentGeneration();
        operations.submit(() -> {
            try {
                if (agentInferenceActive.get()) {
                    throw new IllegalStateException(
                            "Cancel the active Local Agent inference before unloading the model.");
                }
                stopActiveGeneration();
                closeActiveEngine();
                deliver(callback, Boolean.TRUE);
            } catch (Exception exception) {
                deliverError(callback, safeMessage(exception));
            }
        });
        return operation;
    }

    @Override
    public ChatProvider.Request send(List<JSONObject> messages, ChatProvider.Listener listener) {
        if (messages == null || listener == null) {
            throw new IllegalArgumentException("Local chat history and listener are required.");
        }
        String modelId = getRequestedModelId();
        if (modelId == null || modelId.trim().isEmpty()) {
            throw new IllegalStateException("Select an imported local model before chatting.");
        }
        List<JSONObject> requestMessages = new ArrayList<>(messages);
        GenerationOperation operation = new GenerationOperation(listener);
        operation.future = operations.submit(() -> generate(modelId, requestMessages, operation));
        return operation;
    }

    public ChatProvider.Request send(String modelId, List<JSONObject> messages,
                                     ChatProvider.Listener listener) {
        if (modelId == null || modelId.trim().isEmpty()) {
            throw new IllegalArgumentException("Select an imported local model before chatting.");
        }
        if (messages == null || listener == null) {
            throw new IllegalArgumentException("Local chat history and listener are required.");
        }
        GenerationOperation operation = new GenerationOperation(listener);
        List<JSONObject> requestMessages = new ArrayList<>(messages);
        operation.future = operations.submit(() -> generate(modelId, requestMessages, operation));
        return operation;
    }

    public String setRequestedModelId(String modelId) {
        requestedModelId = modelId;
        return requestedModelId;
    }

    private volatile String requestedModelId;

    private String getRequestedModelId() {
        return requestedModelId;
    }

    private void generate(String modelId, List<JSONObject> messages,
                          GenerationOperation operation) {
        ActiveGeneration generation = null;
        try {
            checkCancelled(operation);
            stopActiveGeneration();
            LocalModelRecord record = library.getModel(modelId);
            if (record == null) {
                throw new IllegalStateException("The selected local model is not in the library.");
            }
            boolean alreadyActive = activeEngine != null
                    && record.id.equals(getActiveModelId());
            if (!alreadyActive) library.verifyIntegrity(record);
            LiteRtModelMetadata metadata = record.metadata;
            validateForCpu(metadata);
            ContextBudgeter.Result prompt = ContextBudgeter.build(
                    messages, metadata.maximumContextTokens);

            if (activeEngine != null && !record.id.equals(getActiveModelId())) {
                deliverStatus(operation, "Closing the previous local model…");
                closeActiveEngine();
            }
            if (activeEngine == null) {
                checkCancelled(operation);
                deliverStatus(operation, "Loading " + record.name + " on CPU…");
                initializeActiveEngine(record, operation, prompt.reservedOutputTokens);
            } else if (!record.id.equals(getActiveModelId())) {
                throw new IllegalStateException("A different local model is still active.");
            } else {
                activeModel = record;
            }

            checkCancelled(operation);
            activeEngine.prepare(prompt.reservedOutputTokens);
            generation = new ActiveGeneration(activeEngine, operation);
            activeGeneration = generation;
            ActiveGeneration currentGeneration = generation;
            String contextStatus = "Generating locally on CPU; input context estimate "
                    + prompt.estimatedInputTokens + "/" + prompt.contextTokens + " tokens.";
            if (prompt.omittedMessages > 0) {
                contextStatus += " " + prompt.omittedMessages
                        + " earlier message(s) omitted to preserve recent context.";
            }
            deliverStatus(operation, contextStatus);
            activeEngine.stream(prompt.prompt, new EngineListener() {
                @Override
                public void onChunk(String text) {
                    if (text == null || text.isEmpty() || currentGeneration.isCancelled()
                            || currentGeneration.isFinished()) return;
                    synchronized (currentGeneration.response) {
                        currentGeneration.response.append(text);
                    }
                    ChatProvider.Listener target = currentGeneration.listener();
                    if (target != null) {
                        dispatch(() -> {
                            if (!currentGeneration.isCancelled()) target.onChunk(text);
                        });
                    }
                }

                @Override
                public void onComplete() {
                    completeGeneration(currentGeneration, null);
                }

                @Override
                public void onError(Throwable error) {
                    completeGeneration(currentGeneration, error);
                }
            });
        } catch (Exception exception) {
            if (generation != null) {
                finishGeneration(generation);
            }
            if (!operation.isCancelled()) {
                deliverError(operation, safeMessage(exception));
            } else {
                deliverCancelled(operation);
            }
        }
    }

    private void completeGeneration(ActiveGeneration generation, Throwable error) {
        if (!finishGeneration(generation)) return;
        if (generation.isCancelled()) {
            deliverCancelled(generation.operation);
            return;
        }
        if (error != null) {
            deliverError(generation.operation, safeMessage(error));
            return;
        }
        String response;
        synchronized (generation.response) {
            response = generation.response.toString();
        }
        if (response.trim().isEmpty()) {
            deliverError(generation.operation,
                    "LiteRT-LM completed without producing a response.");
            return;
        }
        deliverComplete(generation.operation, response);
    }

    private boolean finishGeneration(ActiveGeneration generation) {
        if (!generation.markFinished()) return false;
        generation.completed.countDown();
        if (activeGeneration == generation) activeGeneration = null;
        return true;
    }

    private void stopActiveGeneration() throws Exception {
        ActiveGeneration current = activeGeneration;
        if (current == null) return;
        current.cancel();
        if (!current.completed.await(CANCELLATION_WAIT_SECONDS, TimeUnit.SECONDS)) {
            throw new IllegalStateException(
                    "The active local generation did not stop; refusing to initialize another engine.");
        }
    }

    private void closeActiveEngine() throws Exception {
        Engine current = activeEngine;
        LocalModelRecord record = activeModel;
        if (current == null) return;
        current.close();
        activeEngine = null;
        activeModel = null;
        if (engineSlotHeld) {
            engineSlotHeld = false;
            PROCESS_ENGINE_SLOT.release();
        }
        if (record != null) library.cleanupRuntimeCaches(record);
    }

    private void initializeActiveEngine(LocalModelRecord record, GenerationOperation operation,
                                        int maxOutputTokens) throws Exception {
        acquireEngineSlot();
        Engine initialized = null;
        try {
            initialized = runtime.openCpuEngine(record.modelFile);
            if (initialized == null) {
                throw new IllegalStateException("LiteRT-LM did not initialize a model engine.");
            }
            initialized.prepare(maxOutputTokens);
            checkCancelled(operation);
            activeEngine = initialized;
            activeModel = record;
        } catch (Exception exception) {
            if (initialized != null) {
                try {
                    initialized.close();
                } catch (RuntimeException closeError) {
                    exception.addSuppressed(closeError);
                }
            }
            try {
                library.cleanupRuntimeCaches(record);
            } catch (Exception cleanupError) {
                exception.addSuppressed(cleanupError);
            } finally {
                engineSlotHeld = false;
                PROCESS_ENGINE_SLOT.release();
            }
            throw exception;
        }
    }

    private void acquireEngineSlot() {
        if (!PROCESS_ENGINE_SLOT.tryAcquire()) {
            throw new IllegalStateException(
                    "Another LiteRT-LM engine is still active; refusing concurrent model loading.");
        }
        engineSlotHeld = true;
    }

    private void validateForCpu(LiteRtModelMetadata metadata) {
        if (metadata == null || !"LLM".equals(metadata.modelType)
                || !metadata.textInputSupported || metadata.maximumContextTokens <= 0) {
            throw new IllegalStateException("This artifact is not a supported LiteRT-LM text model.");
        }
        if (!metadata.supportsCpuTextInference()) {
            throw new IllegalStateException("This model does not support CPU text inference.");
        }
        if (!metadata.runtimeRequirementMet()) {
            throw new IllegalStateException("This model requires LiteRT-LM "
                    + metadata.minimumRuntimeVersion + "; the installed runtime is "
                    + LiteRtModelMetadata.CURRENT_RUNTIME_VERSION + ".");
        }
    }

    private void cancelCurrentGeneration() {
        ActiveGeneration current = activeGeneration;
        if (current != null) current.cancel();
    }

    private void checkCancelled(GenerationOperation operation) {
        if (operation.isCancelled() || Thread.currentThread().isInterrupted()) {
            throw new java.util.concurrent.CancellationException("Local generation cancelled.");
        }
    }

    private <T> ModelOperation submit(TaskOperation operation, Task<T> task) {
        operation.future = operations.submit(() -> {
            if (operation.isCancelled()) return;
            try {
                task.run();
            } catch (Exception exception) {
                if (!operation.isCancelled()) {
                    deliverError(operation.callback, safeMessage(exception));
                }
            }
        });
        return operation;
    }

    private <T> void deliver(OperationCallback<T> callback, T value) {
        if (callback != null) dispatch(() -> callback.onSuccess(value));
    }

    private void deliverError(OperationCallback<?> callback, String message) {
        if (callback != null) dispatch(() -> callback.onError(message));
    }

    private void deliverError(GenerationOperation operation, String message) {
        ChatProvider.Listener listener = operation.listener();
        if (listener != null && !operation.isCancelled()) {
            operation.clearListener();
            dispatch(() -> listener.onError(message));
        }
    }

    private void deliverStatus(GenerationOperation operation, String message) {
        ChatProvider.Listener listener = operation.listener();
        if (listener != null && !operation.isCancelled()) {
            dispatch(() -> {
                if (!operation.isCancelled()) listener.onStatus(message);
            });
        }
    }

    private void deliverComplete(GenerationOperation operation, String response) {
        if (!operation.isCancelled()) {
            ChatProvider.Listener target = operation.listener();
            if (target == null) return;
            operation.clearListener();
            dispatch(() -> {
                if (!operation.isCancelled()) target.onComplete(response);
            });
        }
    }

    private void deliverCancelled(GenerationOperation operation) {
        ChatProvider.Listener target = operation.listener();
        if (target == null) return;
        operation.clearListener();
        dispatch(() -> {
            target.onCancelled();
        });
    }

    private void dispatch(Runnable callback) {
        callbackExecutor.execute(callback);
    }

    private String safeMessage(Throwable exception) {
        String message = exception.getMessage();
        return message == null || message.trim().isEmpty()
                ? "Local model operation failed." : message;
    }

    private interface Task<T> {
        void run() throws Exception;
    }

    private final class TaskOperation implements ModelOperation, LocalModelLibrary.Cancellation {
        final AtomicBoolean cancelled = new AtomicBoolean();
        volatile Future<?> future;
        volatile InputStream input;
        OperationCallback<?> callback;
        volatile Runnable cancelAction;

        TaskOperation() {}

        TaskOperation(OperationCallback<?> callback) {
            this.callback = callback;
        }

        @Override
        public void cancel() {
            if (!cancelled.compareAndSet(false, true)) return;
            Runnable action = cancelAction;
            if (action != null) action.run();
            InputStream current = input;
            if (current != null) {
                try {
                    current.close();
                } catch (java.io.IOException exception) {
                    deliverError(callback, "Unable to cancel model import: " + safeMessage(exception));
                }
            }
        }

        @Override
        public boolean isCancelled() {
            return cancelled.get();
        }

        @Override
        public void onInputOpened(InputStream opened) {
            input = opened;
        }

        @Override
        public void onInputClosed(InputStream closed) {
            if (input == closed) input = null;
        }
    }

    private final class GenerationOperation implements ChatProvider.Request,
            LocalModelLibrary.Cancellation {
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private volatile ChatProvider.Listener listener;
        private volatile Future<?> future;
        private volatile InputStream input;

        GenerationOperation(ChatProvider.Listener listener) {
            this.listener = listener;
        }

        ChatProvider.Listener listener() {
            return listener;
        }

        void clearListener() {
            listener = null;
        }

        @Override
        public boolean isCancelled() {
            return cancelled.get();
        }

        @Override
        public void onInputOpened(InputStream opened) {
            input = opened;
        }

        @Override
        public void onInputClosed(InputStream closed) {
            if (input == closed) input = null;
        }

        @Override
        public void cancel() {
            if (!cancelled.compareAndSet(false, true)) return;
            clearListener();
            InputStream currentInput = input;
            if (currentInput != null) {
                try {
                    currentInput.close();
                } catch (java.io.IOException exception) {
                    ChatProvider.Listener target = listener();
                    if (target != null) {
                        dispatch(() -> target.onError("Unable to cancel the local operation: "
                                + safeMessage(exception)));
                    }
                }
            }
            ActiveGeneration current = activeGeneration;
            if (current != null && current.operation == this) current.cancel();
        }
    }

    private final class ActiveGeneration {
        final Engine engine;
        final GenerationOperation operation;
        final WeakReference<ChatProvider.Listener> listener;
        final StringBuilder response = new StringBuilder();
        final CountDownLatch completed = new CountDownLatch(1);
        private final AtomicBoolean finished = new AtomicBoolean();

        ActiveGeneration(Engine engine, GenerationOperation operation) {
            this.engine = engine;
            this.operation = operation;
            this.listener = new WeakReference<>(operation.listener());
        }

        boolean isCancelled() {
            return operation.isCancelled();
        }

        ChatProvider.Listener listener() {
            return listener.get();
        }

        boolean isFinished() {
            return finished.get();
        }

        boolean markFinished() {
            return finished.compareAndSet(false, true);
        }

        void cancel() {
            operation.cancelled.set(true);
            try {
                engine.cancel();
            } catch (RuntimeException exception) {
                deliverError(operation, "Unable to cancel local inference: "
                        + safeMessage(exception));
            }
        }
    }
}
